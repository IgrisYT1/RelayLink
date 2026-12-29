package io.relaylink.protocol;

/**
 * Metadata and redemption state for a single invitation created by the host or a delegated moderator.
 */
public final class InviteRecord {
    public final String id;
    public final String secret;
    public final String label;
    public final String createdBy;
    public final long createdAtMs;
    public final long expiresAtMs;
    /** 0 means unlimited uses until revoked or expired. */
    public final int maxUses;
    public final Permission.Role grantedRole;
    /** Empty string means open to anyone holding the code; non-empty restricts to that username. */
    public final String targetFriend;

    private int usedCount;
    private boolean revoked;

    public InviteRecord(
            String id,
            String secret,
            String label,
            String createdBy,
            long createdAtMs,
            long expiresAtMs,
            int maxUses,
            Permission.Role grantedRole,
            String targetFriend) {
        this.id = id;
        this.secret = secret;
        this.label = label == null ? "" : label.trim();
        this.createdBy = createdBy == null ? "" : createdBy;
        this.createdAtMs = createdAtMs;
        this.expiresAtMs = expiresAtMs;
        this.maxUses = Math.max(0, maxUses);
        this.grantedRole = (grantedRole == null || grantedRole == Permission.Role.OWNER || grantedRole == Permission.Role.BANNED)
                ? Permission.Role.MEMBER : grantedRole;
        this.targetFriend = targetFriend == null ? "" : targetFriend.trim();
    }

    public synchronized int usedCount() {
        return usedCount;
    }

    public synchronized boolean isRevoked() {
        return revoked;
    }

    public synchronized void revoke() {
        this.revoked = true;
    }

    public synchronized boolean isExpired(long nowMs) {
        return expiresAtMs > 0 && nowMs >= expiresAtMs;
    }

    public synchronized boolean isExhausted() {
        return maxUses > 0 && usedCount >= maxUses;
    }

    public synchronized boolean isActive(long nowMs) {
        return !revoked && !isExpired(nowMs) && !isExhausted();
    }

    public synchronized boolean matchesTarget(String playerName) {
        return targetFriend.isEmpty() || targetFriend.equalsIgnoreCase(playerName);
    }

    public synchronized boolean consumeUse(long nowMs) {
        if (!isActive(nowMs)) {
            return false;
        }
        usedCount++;
        return true;
    }

    public synchronized String usesSummary() {
        if (maxUses == 0) {
            return usedCount + "/∞";
        }
        return usedCount + "/" + maxUses;
    }

    public synchronized String expirySummary(long nowMs) {
        if (revoked) {
            return "Revoked";
        }
        if (expiresAtMs <= 0) {
            return "Never";
        }
        long remainSec = (expiresAtMs - nowMs) / 1000L;
        if (remainSec <= 0) {
            return "Expired";
        }
        if (remainSec < 60) {
            return remainSec + "s";
        }
        if (remainSec < 3600) {
            return (remainSec / 60) + "m";
        }
        if (remainSec < 86_400) {
            return (remainSec / 3600) + "h";
        }
        return (remainSec / 86_400) + "d";
    }
}
