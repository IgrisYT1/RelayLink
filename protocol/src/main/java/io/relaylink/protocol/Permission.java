package io.relaylink.protocol;

import java.util.EnumSet;
import java.util.Set;

/**
 * Granular permissions controlled by the world host.
 */
public enum Permission {
    AUTO_ACCEPT_JOIN,
    BYPASS_RESERVED_SLOTS,
    KICK_PLAYERS,
    BAN_PLAYERS,
    MANAGE_INVITES,
    SET_PLAYER_CAP,
    SERVER_COMMANDS,
    USE_CHEATS_ROLE;

    /** Role hierarchy from highest to lowest authority. */
    public enum Role {
        OWNER("Owner", 100, EnumSet.allOf(Permission.class)),
        CO_HOST("Co-Host", 80, EnumSet.of(
                AUTO_ACCEPT_JOIN, BYPASS_RESERVED_SLOTS, KICK_PLAYERS, BAN_PLAYERS,
                MANAGE_INVITES, SET_PLAYER_CAP, SERVER_COMMANDS, USE_CHEATS_ROLE)),
        MODERATOR("Moderator", 60, EnumSet.of(
                AUTO_ACCEPT_JOIN, BYPASS_RESERVED_SLOTS, KICK_PLAYERS, BAN_PLAYERS,
                MANAGE_INVITES, SERVER_COMMANDS)),
        TRUSTED("Trusted", 40, EnumSet.of(
                AUTO_ACCEPT_JOIN, BYPASS_RESERVED_SLOTS)),
        MEMBER("Member", 20, EnumSet.noneOf(Permission.class)),
        GUEST("Guest", 10, EnumSet.noneOf(Permission.class)),
        BANNED("Banned", 0, EnumSet.noneOf(Permission.class));

        private final String displayName;
        private final int rank;
        private final Set<Permission> permissions;

        Role(String displayName, int rank, Set<Permission> permissions) {
            this.displayName = displayName;
            this.rank = rank;
            this.permissions = permissions;
        }

        public String displayName() {
            return displayName;
        }

        public int rank() {
            return rank;
        }

        public boolean has(Permission permission) {
            return permissions.contains(permission);
        }

        public boolean isAtLeast(Role other) {
            return this.rank >= other.rank;
        }

        public Role nextAssignable() {
            return switch (this) {
                case GUEST -> MEMBER;
                case MEMBER -> TRUSTED;
                case TRUSTED -> MODERATOR;
                case MODERATOR -> CO_HOST;
                case CO_HOST -> GUEST;
                case OWNER, BANNED -> this;
            };
        }

        public static Role fromName(String raw) {
            Role parsed = parseOptional(raw);
            return parsed != null ? parsed : GUEST;
        }

        /** Parses a role name, display name, or common alias; returns {@code null} if unrecognized. */
        public static Role parseOptional(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String clean = raw.trim().toLowerCase(java.util.Locale.ROOT);
            switch (clean) {
                case "mod", "moderator" -> { return MODERATOR; }
                case "cohost", "co-host", "co_host" -> { return CO_HOST; }
                case "trust", "trusted" -> { return TRUSTED; }
                case "mem", "member" -> { return MEMBER; }
                case "guest" -> { return GUEST; }
                case "ban", "banned" -> { return BANNED; }
                case "owner" -> { return OWNER; }
                default -> {}
            }
            for (Role r : values()) {
                if (r.name().equalsIgnoreCase(clean) || r.displayName.equalsIgnoreCase(clean)) {
                    return r;
                }
            }
            return null;
        }
    }
}
