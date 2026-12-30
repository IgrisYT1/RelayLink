package io.relaylink.protocol;

/**
 * Exponential backoff reconnect state machine used for both host relay tunnel recovery
 * and guest disconnect recovery.
 */
public final class ReconnectPolicy {
    public enum State { IDLE, CONNECTED, RECONNECTING, FAILED, CANCELLED }

    private final long baseDelayMs;
    private final long maxDelayMs;
    private final int maxAttempts;

    private State state = State.IDLE;
    private int attempts;
    private long nextRetryAtMs;

    public ReconnectPolicy(long baseDelayMs, long maxDelayMs, int maxAttempts) {
        this.baseDelayMs = Math.max(100L, baseDelayMs);
        this.maxDelayMs = Math.max(this.baseDelayMs, maxDelayMs);
        this.maxAttempts = maxAttempts;
    }

    public static ReconnectPolicy forHostRelay() {
        // Host relay keeps retrying with backoff capped at 30s (0 = unlimited while hosting).
        return new ReconnectPolicy(1_500L, 30_000L, 0);
    }

    public static ReconnectPolicy forGuestRecovery() {
        // Guest tries up to 6 times with exponential backoff (2s, 4s, 8s, 16s, 20s, 20s).
        return new ReconnectPolicy(2_000L, 20_000L, 6);
    }

    public synchronized State state() {
        return state;
    }

    public synchronized int attempts() {
        return attempts;
    }

    public synchronized int maxAttempts() {
        return maxAttempts;
    }

    public synchronized long nextRetryAtMs() {
        return nextRetryAtMs;
    }

    public synchronized long remainingDelayMs(long nowMs) {
        return state == State.RECONNECTING ? Math.max(0L, nextRetryAtMs - nowMs) : 0L;
    }

    public synchronized boolean shouldAttemptNow(long nowMs) {
        return state == State.RECONNECTING && nowMs >= nextRetryAtMs;
    }

    public synchronized void onConnected() {
        state = State.CONNECTED;
        attempts = 0;
        nextRetryAtMs = 0L;
    }

    public synchronized boolean onDisconnected(long nowMs) {
        if (state == State.CANCELLED) {
            return false;
        }
        attempts++;
        if (maxAttempts > 0 && attempts > maxAttempts) {
            state = State.FAILED;
            nextRetryAtMs = 0L;
            return false;
        }
        long delay = baseDelayMs;
        for (int i = 1; i < attempts && delay < maxDelayMs; i++) {
            delay = delay > maxDelayMs / 2L ? maxDelayMs : delay * 2L;
        }
        state = State.RECONNECTING;
        nextRetryAtMs = nowMs + delay;
        return true;
    }

    public synchronized void triggerImmediate(long nowMs) {
        if (state == State.CANCELLED || state == State.FAILED) {
            attempts = 0;
        }
        state = State.RECONNECTING;
        nextRetryAtMs = nowMs;
    }

    public synchronized void cancel() {
        state = State.CANCELLED;
        nextRetryAtMs = 0L;
    }

    public synchronized void reset() {
        state = State.IDLE;
        attempts = 0;
        nextRetryAtMs = 0L;
    }
}
