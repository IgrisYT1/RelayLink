package io.relaylink.protocol;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * Authoritative host-side admission gate supporting:
 * <ul>
 *   <li>Player capacity up to 100 with reserved slots for trusted/staff roles</li>
 *   <li>Own invitation system (single-use, multi-use, expiring, role-granting, friend-locked)</li>
 *   <li>Friend system trust / block checks and optional auto-accept</li>
 *   <li>Host permissions, bans, and per-player roles</li>
 *   <li>Seamless rejoin recovery using derived HMAC rejoin keys</li>
 *   <li>Per-player knock rate limiting</li>
 * </ul>
 */
public final class HostGate {
    public enum Decision {
        ALLOWED,
        DENIED,
        WRONG_ID,
        ID_USED,
        INVITE_EXPIRED,
        INVITE_WRONG_RECIPIENT,
        NAME_TAKEN,
        SERVER_FULL,
        BANNED,
        BLOCKED,
        WORLD_CLOSED,
        REPLACED,
        RATE_LIMITED,
        PASSWORD_REQUIRED,
        WRONG_PASSWORD,
        PASSWORD_RATE_LIMITED
    }

    public record PendingRequest(
            String playerName,
            String inviteId,
            String inviteLabel,
            Permission.Role proposedRole,
            long requestedAtMs
    ) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long RATE_WINDOW_MS = 60_000L;

    private final String hostName;
    private final HostPermissions permissions;
    private final InviteManager invites;
    private final Predicate<String> isTrustedFriend;
    private final Predicate<String> isBlockedFriend;
    private final Predicate<String> isKnownFriend;

    private final Map<String, PendingEntry> requests = new LinkedHashMap<>();
    private final Map<String, String> rejoinKeys = new HashMap<>();
    private final Map<String, Deque<Long>> knockHistory = new HashMap<>();

    private InviteRecord primaryInvite;
    private boolean closed;

    private static final class PendingEntry {
        final PendingRequest info;
        final InviteRecord invite;
        final CompletableFuture<Decision> future = new CompletableFuture<>();

        PendingEntry(PendingRequest info, InviteRecord invite) {
            this.info = info;
            this.invite = invite;
        }
    }

    public HostGate(
            String hostName,
            HostPermissions permissions,
            InviteManager invites,
            Predicate<String> isTrustedFriend,
            Predicate<String> isBlockedFriend,
            Predicate<String> isKnownFriend) {
        this.hostName = hostName;
        this.permissions = permissions;
        this.invites = invites;
        this.isTrustedFriend = isTrustedFriend == null ? n -> false : isTrustedFriend;
        this.isBlockedFriend = isBlockedFriend == null ? n -> false : isBlockedFriend;
        this.isKnownFriend = isKnownFriend == null ? n -> false : isKnownFriend;
        this.primaryInvite = invites.createSingleUse(hostName, permissions.defaultInviteRole());
    }

    /** Convenience constructor for unit tests or minimal setups. */
    public HostGate(String hostName) {
        this(hostName, new HostPermissions(), new InviteManager(), n -> false, n -> false, n -> false);
    }

    public static byte[] newNonce() {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        return nonce;
    }

    public HostPermissions permissions() {
        return permissions;
    }

    public InviteManager invites() {
        return invites;
    }

    public synchronized InviteRecord primaryInvite() {
        if (primaryInvite == null || !primaryInvite.isActive(System.currentTimeMillis())) {
            primaryInvite = invites.createSingleUse(hostName, permissions.defaultInviteRole());
        }
        return primaryInvite;
    }

    /** Updates an unused primary invite immediately when the host changes the default join role. */
    public synchronized InviteRecord syncPrimaryInviteRole() {
        Permission.Role target = permissions.defaultInviteRole();
        if (primaryInvite == null || !primaryInvite.isActive(System.currentTimeMillis())) {
            primaryInvite = invites.createSingleUse(hostName, target);
        } else if (primaryInvite.grantedRole != target && primaryInvite.usedCount() == 0) {
            primaryInvite.revoke();
            primaryInvite = invites.createSingleUse(hostName, target);
        }
        return primaryInvite;
    }

    public synchronized String secret() {
        return primaryInvite().secret;
    }

    public synchronized List<PendingRequest> pendingRequests() {
        List<PendingRequest> list = new ArrayList<>(requests.size());
        for (PendingEntry entry : requests.values()) {
            list.add(entry.info);
        }
        return list;
    }

    public synchronized List<String> pending() {
        List<String> names = new ArrayList<>(requests.size());
        for (PendingEntry entry : requests.values()) {
            names.add(entry.info.playerName());
        }
        return names;
    }

    public synchronized CompletableFuture<Decision> request(
            String name, byte[] nonce, byte[] answer, boolean nameOnline, int currentOnlinePlayers) {
        if (closed) {
            return done(Decision.WORLD_CLOSED);
        }
        if (name == null || name.isBlank()) {
            return done(Decision.WRONG_ID);
        }
        String key = normalize(name);
        if (name.equalsIgnoreCase(hostName)) {
            return done(Decision.NAME_TAKEN);
        }
        if (permissions.isBanned(name)) {
            return done(Decision.BANNED);
        }
        if (isBlockedFriend.test(name)) {
            return done(Decision.BLOCKED);
        }
        if (!allowRate(key)) {
            return done(Decision.RATE_LIMITED);
        }

        // Rejoin token check runs before invite lookup so dropped players can recover even after
        // a single-use invite was consumed or rotated.
        String rejoinKey = rejoinKeys.get(key);
        if (permissions.allowGuestRejoin() && rejoinKey != null && Proof.matches(rejoinKey, nonce, name, answer)) {
            if (nameOnline) {
                return done(Decision.NAME_TAKEN);
            }
            if (!permissions.canJoinConsideringCapacity(currentOnlinePlayers, name)) {
                return done(Decision.SERVER_FULL);
            }
            return done(Decision.ALLOWED);
        }

        InviteManager.MatchResult match = invites.matchProof(name, nonce, answer);
        switch (match.status()) {
            case NOT_FOUND -> {
                return done(Decision.WRONG_ID);
            }
            case REVOKED, EXHAUSTED -> {
                return done(Decision.ID_USED);
            }
            case EXPIRED -> {
                return done(Decision.INVITE_EXPIRED);
            }
            case WRONG_RECIPIENT -> {
                return done(Decision.INVITE_WRONG_RECIPIENT);
            }
            case VALID -> { /* continue */ }
        }

        if (permissions.friendOnlyMode() && !isKnownFriend.test(name) && !isTrustedFriend.test(name)) {
            return done(Decision.DENIED);
        }
        if (nameOnline) {
            return done(Decision.NAME_TAKEN);
        }

        InviteRecord invite = match.invite();
        // Temporarily elevate capacity check if the invite itself grants a slot-bypassing role.
        Permission.Role existingRole = permissions.roleOf(name);
        Permission.Role effectiveRole = invite.grantedRole.rank() > existingRole.rank() ? invite.grantedRole : existingRole;
        int publicLimit = Math.max(1, permissions.maxPlayers() - permissions.reservedSlots());
        boolean hasCapacity = currentOnlinePlayers < permissions.maxPlayers()
                && (currentOnlinePlayers < publicLimit || effectiveRole.has(Permission.BYPASS_RESERVED_SLOTS));
        if (!hasCapacity) {
            return done(Decision.SERVER_FULL);
        }

        boolean autoApprove = (permissions.autoAcceptTrusted() && isTrustedFriend.test(name))
                || (permissions.autoAcceptValidInvites() && invite.maxUses != 1);
        if (autoApprove) {
            Decision approved = finalizeAcceptance(name, key, invite, effectiveRole);
            return done(approved);
        }

        PendingRequest info = new PendingRequest(
                name, invite.id, invite.label, effectiveRole, System.currentTimeMillis());
        PendingEntry entry = new PendingEntry(info, invite);
        PendingEntry earlier = requests.put(key, entry);
        if (earlier != null) {
            earlier.future.complete(Decision.REPLACED);
        }
        return entry.future;
    }

    /** Backwards-compatible overload for simple callers/tests assuming online=0. */
    public CompletableFuture<Decision> request(String name, byte[] nonce, byte[] answer, boolean nameOnline) {
        return request(name, nonce, answer, nameOnline, nameOnline ? 1 : 0);
    }

    public void accept(String name) {
        List<CompletableFuture<Decision>> invalidated = new ArrayList<>();
        CompletableFuture<Decision> acceptedFuture;
        Decision result;
        synchronized (this) {
            String key = normalize(name);
            PendingEntry entry = requests.remove(key);
            if (entry == null) {
                return;
            }
            acceptedFuture = entry.future;
            result = finalizeAcceptance(entry.info.playerName(), key, entry.invite, entry.info.proposedRole());
            if (entry.invite.isExhausted()) {
                invalidated.addAll(drainUsingInvite(entry.invite.id));
            }
        }
        acceptedFuture.complete(result);
        invalidated.forEach(f -> f.complete(Decision.ID_USED));
    }

    public void deny(String name) {
        CompletableFuture<Decision> future;
        synchronized (this) {
            PendingEntry entry = requests.remove(normalize(name));
            future = entry == null ? null : entry.future;
        }
        if (future != null) {
            future.complete(Decision.DENIED);
        }
    }

    public synchronized void cancel(String name, CompletableFuture<Decision> request) {
        String key = normalize(name);
        PendingEntry entry = requests.get(key);
        if (entry != null && entry.future == request) {
            requests.remove(key);
        }
    }

    /** Rotates the primary single-use invite and turns away anyone waiting on the old one. */
    public InviteRecord renew() {
        List<CompletableFuture<Decision>> waiting = new ArrayList<>();
        InviteRecord fresh;
        synchronized (this) {
            if (primaryInvite != null) {
                String oldId = primaryInvite.id;
                primaryInvite.revoke();
                waiting.addAll(drainUsingInvite(oldId));
            }
            fresh = invites.createSingleUse(hostName, permissions.defaultInviteRole());
            primaryInvite = fresh;
        }
        waiting.forEach(f -> f.complete(Decision.ID_USED));
        return fresh;
    }

    /** Revokes a single invite and immediately rejects any pending requests using it. */
    public boolean revokeInvite(String id) {
        List<CompletableFuture<Decision>> waiting;
        boolean revoked;
        synchronized (this) {
            revoked = invites.revoke(id);
            waiting = revoked ? drainUsingInvite(id) : List.of();
        }
        waiting.forEach(f -> f.complete(Decision.ID_USED));
        return revoked;
    }

    /** Revokes all invites and immediately rejects any pending requests waiting on them. */
    public int revokeAllInvites() {
        List<CompletableFuture<Decision>> waiting;
        int count;
        synchronized (this) {
            count = invites.revokeAll();
            waiting = drainAll();
        }
        waiting.forEach(f -> f.complete(Decision.ID_USED));
        return count;
    }

    public synchronized void forget(String name) {
        rejoinKeys.remove(normalize(name));
    }

    public synchronized Optional<String> getRejoinKey(String name) {
        return Optional.ofNullable(rejoinKeys.get(normalize(name)));
    }

    public void close() {
        List<CompletableFuture<Decision>> waiting;
        synchronized (this) {
            closed = true;
            rejoinKeys.clear();
            knockHistory.clear();
            waiting = drainAll();
        }
        waiting.forEach(f -> f.complete(Decision.WORLD_CLOSED));
    }

    private Decision finalizeAcceptance(String name, String key, InviteRecord invite, Permission.Role effectiveRole) {
        long now = System.currentTimeMillis();
        if (!invite.consumeUse(now)) {
            return Decision.ID_USED;
        }
        rejoinKeys.put(key, Proof.rejoinKey(invite.secret, name));
        if (effectiveRole.rank() > permissions.roleOf(name).rank() && effectiveRole != Permission.Role.OWNER) {
            permissions.setRole(name, effectiveRole);
        }
        if (primaryInvite != null && primaryInvite.id.equals(invite.id) && invite.isExhausted()) {
            primaryInvite = invites.createSingleUse(hostName, permissions.defaultInviteRole());
        }
        return Decision.ALLOWED;
    }

    private boolean allowRate(String key) {
        long now = System.currentTimeMillis();
        if (knockHistory.size() > 256) {
            knockHistory.entrySet().removeIf(e -> {
                Deque<Long> d = e.getValue();
                while (!d.isEmpty() && now - d.peekFirst() > RATE_WINDOW_MS) {
                    d.pollFirst();
                }
                return d.isEmpty();
            });
        }
        Deque<Long> deque = knockHistory.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!deque.isEmpty() && now - deque.peekFirst() > RATE_WINDOW_MS) {
            deque.pollFirst();
        }
        if (deque.size() >= permissions.maxKnocksPerMinute()) {
            return false;
        }
        deque.addLast(now);
        return true;
    }

    private List<CompletableFuture<Decision>> drainUsingInvite(String inviteId) {
        List<CompletableFuture<Decision>> out = new ArrayList<>();
        requests.entrySet().removeIf(e -> {
            if (e.getValue().invite.id.equals(inviteId)) {
                out.add(e.getValue().future);
                return true;
            }
            return false;
        });
        return out;
    }

    private List<CompletableFuture<Decision>> drainAll() {
        List<CompletableFuture<Decision>> out = new ArrayList<>(requests.size());
        for (PendingEntry e : requests.values()) {
            out.add(e.future);
        }
        requests.clear();
        return out;
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static CompletableFuture<Decision> done(Decision decision) {
        return CompletableFuture.completedFuture(decision);
    }
}
