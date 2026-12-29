package io.relaylink.protocol;

import java.util.Locale;

/**
 * Persistent friend record for RelayLink's built-in friend system.
 */
public final class FriendEntry {
    public enum Status {
        PENDING("Pending"),
        FRIEND("Friend"),
        TRUSTED("Trusted"),
        BLOCKED("Blocked");

        private final String displayName;

        Status(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }
    }

    public String name;
    public String alias;
    public Status status;
    public boolean favorite;
    public String note;
    public long addedAtMs;
    public long lastSeenAtMs;
    public int totalJoins;

    public FriendEntry() {
        this.name = "";
        this.alias = "";
        this.status = Status.FRIEND;
        this.note = "";
    }

    public FriendEntry(String name, Status status) {
        this.name = name.trim();
        this.alias = "";
        this.status = status == null ? Status.FRIEND : status;
        this.favorite = false;
        this.note = "";
        this.addedAtMs = System.currentTimeMillis();
        this.lastSeenAtMs = 0L;
        this.totalJoins = 0;
    }

    public String key() {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    public String label() {
        return (alias != null && !alias.isBlank()) ? alias + " (" + name + ")" : name;
    }

    public boolean isTrusted() {
        return status == Status.TRUSTED;
    }

    public boolean isBlocked() {
        return status == Status.BLOCKED;
    }

    public void recordJoin() {
        this.lastSeenAtMs = System.currentTimeMillis();
        this.totalJoins++;
    }
}
