package io.relaylink.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Host-controlled permissions, player capacity (up to 100), reserved slots,
 * per-player roles, and persistent ban list.
 */
public final class HostPermissions {
    public record BanEntry(String name, String reason, long bannedAtMs, long expiresAtMs) {
        public boolean isExpired(long nowMs) {
            return expiresAtMs > 0 && nowMs >= expiresAtMs;
        }
    }

    public enum ConnectionMode {
        CLOUD_AND_DIRECT("Cloud Relay + Direct"),
        CLOUD_ONLY("Cloud Relay Only"),
        DIRECT_ONLY("Direct / LAN Only");

        private final String displayName;

        ConnectionMode(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        public ConnectionMode next() {
            return values()[(ordinal() + 1) % values().length];
        }
    }

    private int maxPlayers = BrandConfig.DEFAULT_PLAYER_CAP;
    private int reservedSlots = 2;
    private boolean autoAcceptTrusted = true;
    private boolean autoAcceptValidInvites = false;
    private boolean allowDirectConnections = true;
    private boolean allowGuestRejoin = true;
    private boolean grantOpToCoHosts = true;
    private boolean autoReconnect = true;
    private boolean friendOnlyMode = false;
    private int maxKnocksPerMinute = 10;
    private Permission.Role defaultInviteRole = Permission.Role.MEMBER;
    private ConnectionMode connectionMode = ConnectionMode.CLOUD_AND_DIRECT;

    private final Map<String, Permission.Role> playerRoles = new LinkedHashMap<>();
    private final Map<String, BanEntry> bans = new LinkedHashMap<>();

    public synchronized int maxPlayers() {
        return maxPlayers;
    }

    public synchronized void setMaxPlayers(int value) {
        this.maxPlayers = Math.max(BrandConfig.MIN_PLAYER_CAP, Math.min(BrandConfig.MAX_PLAYER_CAP, value));
        if (this.reservedSlots >= this.maxPlayers) {
            this.reservedSlots = Math.max(0, this.maxPlayers - 1);
        }
    }

    public synchronized int reservedSlots() {
        return reservedSlots;
    }

    public synchronized void setReservedSlots(int value) {
        int upper = Math.min(BrandConfig.MAX_RESERVED_SLOTS, Math.max(0, maxPlayers - 1));
        this.reservedSlots = Math.max(0, Math.min(upper, value));
    }

    public synchronized boolean autoAcceptTrusted() {
        return autoAcceptTrusted;
    }

    public synchronized void setAutoAcceptTrusted(boolean autoAcceptTrusted) {
        this.autoAcceptTrusted = autoAcceptTrusted;
    }

    public synchronized boolean autoAcceptValidInvites() {
        return autoAcceptValidInvites;
    }

    public synchronized void setAutoAcceptValidInvites(boolean autoAcceptValidInvites) {
        this.autoAcceptValidInvites = autoAcceptValidInvites;
    }

    public synchronized boolean allowDirectConnections() {
        return allowDirectConnections;
    }

    public synchronized void setAllowDirectConnections(boolean allowDirectConnections) {
        this.allowDirectConnections = allowDirectConnections;
    }

    public synchronized boolean allowGuestRejoin() {
        return allowGuestRejoin;
    }

    public synchronized void setAllowGuestRejoin(boolean allowGuestRejoin) {
        this.allowGuestRejoin = allowGuestRejoin;
    }

    public synchronized boolean grantOpToCoHosts() {
        return grantOpToCoHosts;
    }

    public synchronized void setGrantOpToCoHosts(boolean grantOpToCoHosts) {
        this.grantOpToCoHosts = grantOpToCoHosts;
    }

    public synchronized boolean autoReconnect() {
        return autoReconnect;
    }

    public synchronized void setAutoReconnect(boolean autoReconnect) {
        this.autoReconnect = autoReconnect;
    }

    public synchronized boolean friendOnlyMode() {
        return friendOnlyMode;
    }

    public synchronized void setFriendOnlyMode(boolean friendOnlyMode) {
        this.friendOnlyMode = friendOnlyMode;
    }

    public synchronized int maxKnocksPerMinute() {
        return maxKnocksPerMinute;
    }

    public synchronized void setMaxKnocksPerMinute(int maxKnocksPerMinute) {
        this.maxKnocksPerMinute = Math.max(1, Math.min(120, maxKnocksPerMinute));
    }

    public synchronized Permission.Role defaultInviteRole() {
        return defaultInviteRole;
    }

    public synchronized void setDefaultInviteRole(Permission.Role role) {
        if (role != null && role != Permission.Role.OWNER && role != Permission.Role.BANNED) {
            this.defaultInviteRole = role;
        }
    }

    public synchronized ConnectionMode connectionMode() {
        return connectionMode;
    }

    public synchronized void setConnectionMode(ConnectionMode mode) {
        if (mode != null) {
            this.connectionMode = mode;
        }
    }

    public synchronized Permission.Role roleOf(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return Permission.Role.GUEST;
        }
        String key = normalize(playerName);
        if (isBanned(key)) {
            return Permission.Role.BANNED;
        }
        return playerRoles.getOrDefault(key, Permission.Role.GUEST);
    }

    private int rolesRevision;

    public synchronized int rolesRevision() {
        return rolesRevision;
    }

    public synchronized void setRole(String playerName, Permission.Role role) {
        if (playerName == null || playerName.isBlank() || role == null || role == Permission.Role.OWNER) {
            return;
        }
        String key = normalize(playerName);
        if (role == Permission.Role.BANNED) {
            ban(playerName, "Banned by host", 0L);
            return;
        }
        bans.remove(key);
        if (role == Permission.Role.GUEST) {
            playerRoles.remove(key);
        } else {
            playerRoles.put(key, role);
        }
        rolesRevision++;
    }

    public synchronized Map<String, Permission.Role> allRoles() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(playerRoles));
    }

    public synchronized void ban(String playerName, String reason, long durationMs) {
        if (playerName == null || playerName.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        long expires = durationMs > 0 ? now + durationMs : 0L;
        String key = normalize(playerName);
        bans.put(key, new BanEntry(playerName.trim(), reason == null ? "Banned by host" : reason, now, expires));
        playerRoles.remove(key);
        rolesRevision++;
    }

    public synchronized boolean unban(String playerName) {
        if (playerName == null) {
            return false;
        }
        boolean removed = bans.remove(normalize(playerName)) != null;
        if (removed) {
            rolesRevision++;
        }
        return removed;
    }

    public synchronized boolean isBanned(String playerName) {
        return getBan(playerName).isPresent();
    }

    public synchronized Optional<BanEntry> getBan(String playerName) {
        if (playerName == null) {
            return Optional.empty();
        }
        String key = normalize(playerName);
        BanEntry entry = bans.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.isExpired(System.currentTimeMillis())) {
            bans.remove(key);
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    public synchronized Map<String, BanEntry> allBans() {
        long now = System.currentTimeMillis();
        bans.entrySet().removeIf(e -> e.getValue().isExpired(now));
        return Collections.unmodifiableMap(new LinkedHashMap<>(bans));
    }

    public synchronized boolean canJoinConsideringCapacity(int currentOnlinePlayers, String playerName) {
        if (currentOnlinePlayers >= maxPlayers) {
            return false;
        }
        Permission.Role role = roleOf(playerName);
        int publicLimit = Math.max(1, maxPlayers - reservedSlots);
        return currentOnlinePlayers < publicLimit || role.has(Permission.BYPASS_RESERVED_SLOTS);
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }
}
