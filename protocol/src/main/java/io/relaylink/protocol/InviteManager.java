package io.relaylink.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages RelayLink invitations: single-use, multi-use, unlimited, time-limited,
 * role-granting, and friend-locked invite codes.
 */
public final class InviteManager {
    public record MatchResult(InviteRecord invite, MatchStatus status) {}

    public enum MatchStatus {
        VALID,
        NOT_FOUND,
        REVOKED,
        EXPIRED,
        EXHAUSTED,
        WRONG_RECIPIENT
    }

    private static final int MAX_STORED_INVITES = 256;

    private final Map<String, InviteRecord> byId = new LinkedHashMap<>();

    public synchronized InviteRecord create(
            String label,
            String createdBy,
            int maxUses,
            long ttlMs,
            Permission.Role grantedRole,
            String targetFriend) {
        long now = System.currentTimeMillis();
        if (byId.size() >= MAX_STORED_INVITES) {
            pruneOldestInactiveLocked(now);
        }
        long expires = ttlMs > 0 ? now + ttlMs : 0L;
        String id = UUID.randomUUID().toString().substring(0, 8);
        String secret = InviteCode.newSecret();
        InviteRecord record = new InviteRecord(
                id, secret, label, createdBy, now, expires, maxUses, grantedRole, targetFriend);
        byId.put(id, record);
        return record;
    }

    private void pruneOldestInactiveLocked(long now) {
        int targetRemove = Math.max(1, byId.size() - MAX_STORED_INVITES + 32);
        var it = byId.entrySet().iterator();
        while (it.hasNext() && targetRemove > 0) {
            if (!it.next().getValue().isActive(now)) {
                it.remove();
                targetRemove--;
            }
        }
    }

    public synchronized InviteRecord createSingleUse(String createdBy, Permission.Role role) {
        return create("Single-use", createdBy, 1, 0L, role, "");
    }

    public synchronized InviteRecord createForFriend(String createdBy, String friendName, Permission.Role role, long ttlMs) {
        return create("For " + friendName, createdBy, 1, ttlMs, role, friendName);
    }

    public synchronized Optional<InviteRecord> get(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public synchronized List<InviteRecord> all() {
        return new ArrayList<>(byId.values());
    }

    public synchronized List<InviteRecord> active() {
        long now = System.currentTimeMillis();
        List<InviteRecord> out = new ArrayList<>();
        for (InviteRecord r : byId.values()) {
            if (r.isActive(now)) {
                out.add(r);
            }
        }
        return out;
    }

    public synchronized boolean revoke(String id) {
        InviteRecord record = byId.get(id);
        if (record == null || record.isRevoked()) {
            return false;
        }
        record.revoke();
        return true;
    }

    public synchronized int revokeAll() {
        int count = 0;
        for (InviteRecord r : byId.values()) {
            if (!r.isRevoked()) {
                r.revoke();
                count++;
            }
        }
        return count;
    }

    public synchronized void clear() {
        byId.clear();
    }

    /** Matches an HMAC proof against any registered invitation secret. */
    public synchronized MatchResult matchProof(String playerName, byte[] nonce, byte[] answer) {
        long now = System.currentTimeMillis();
        MatchResult fallbackFailure = null;
        for (InviteRecord record : byId.values()) {
            if (!Proof.matches(record.secret, nonce, playerName, answer)) {
                continue;
            }
            if (record.isRevoked()) {
                fallbackFailure = new MatchResult(record, MatchStatus.REVOKED);
                continue;
            }
            if (record.isExpired(now)) {
                fallbackFailure = new MatchResult(record, MatchStatus.EXPIRED);
                continue;
            }
            if (record.isExhausted()) {
                fallbackFailure = new MatchResult(record, MatchStatus.EXHAUSTED);
                continue;
            }
            if (!record.matchesTarget(playerName)) {
                fallbackFailure = new MatchResult(record, MatchStatus.WRONG_RECIPIENT);
                continue;
            }
            return new MatchResult(record, MatchStatus.VALID);
        }
        return fallbackFailure != null ? fallbackFailure : new MatchResult(null, MatchStatus.NOT_FOUND);
    }

    public synchronized int pruneInactive() {
        long now = System.currentTimeMillis();
        int before = byId.size();
        byId.entrySet().removeIf(e -> !e.getValue().isActive(now));
        return before - byId.size();
    }
}
