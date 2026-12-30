package io.relaylink.protocol;

/**
 * Synchronized guest connection, cloud-fallback, and auto-reconnect state machine.
 * <p>Keeping all mutable attempt flags under a single monitor guarantees that rapid
 * disconnect, cancel, probe-completion, and retry events cannot interleave or trigger
 * duplicate concurrent reconnects.
 */
public final class GuestSessionState {
    /** Outcome reported after handling a play-phase or login-screen disconnect event. */
    public enum DisconnectOutcome {
        IGNORED,
        CLOUD_FALLBACK_QUEUED,
        RECONNECT_SCHEDULED
    }

    /** Snapshot handed to the client when executing the one-time cloud fallback. */
    public record FallbackAction(long attemptId, InviteCode invite, String joinKey) {}

    private final ReconnectPolicy reconnect;

    private long attemptId;
    private InviteCode invite;
    private String joinKey = "";
    private boolean intentionalDisconnect;
    private boolean inSession;
    private boolean connecting;
    private boolean directRouteSelected;
    private boolean joinedCurrentAttempt;
    private boolean cloudFallbackAttempted;
    private boolean cloudFallbackPending;

    public GuestSessionState(ReconnectPolicy reconnect) {
        if (reconnect == null) {
            throw new IllegalArgumentException("reconnect must not be null");
        }
        this.reconnect = reconnect;
    }

    /** Starts a fresh join attempt and returns its unique attempt ID. */
    public synchronized long startAttempt(InviteCode code, String key, boolean resetPolicy) {
        attemptId++;
        invite = code;
        joinKey = key == null ? "" : key;
        intentionalDisconnect = false;
        inSession = true;
        connecting = true;
        directRouteSelected = false;
        joinedCurrentAttempt = false;
        cloudFallbackAttempted = false;
        cloudFallbackPending = false;
        if (resetPolicy) {
            reconnect.reset();
        }
        return attemptId;
    }

    /** Clears the connecting flag if starting an attempt failed before connecting (e.g. missing invite). */
    public synchronized void clearConnectingIfIdle(long expectedAttemptId) {
        if (attemptId == expectedAttemptId) {
            connecting = false;
        }
    }

    public synchronized boolean isCurrentAttempt(long id) {
        return !intentionalDisconnect && id == attemptId;
    }

    /**
     * Marks the start of connecting over a specific route for {@code id}.
     * Returns {@code false} if {@code id} is stale or was intentionally cancelled.
     */
    public synchronized boolean beginRouteConnect(long id, boolean isDirect) {
        if (!isCurrentAttempt(id)) {
            return false;
        }
        connecting = true;
        directRouteSelected = isDirect;
        joinedCurrentAttempt = false;
        return true;
    }

    public synchronized void markIntentionalDisconnect() {
        intentionalDisconnect = true;
        connecting = false;
        cloudFallbackPending = false;
        attemptId++;
        reconnect.cancel();
    }

    public synchronized void onJoinedWorld() {
        connecting = false;
        joinedCurrentAttempt = true;
        cloudFallbackPending = false;
        reconnect.onConnected();
    }

    public synchronized DisconnectOutcome onUnexpectedDisconnect(boolean autoReconnectEnabled, long nowMs) {
        connecting = false;
        if (intentionalDisconnect) {
            return DisconnectOutcome.IGNORED;
        }
        if (queueCloudFallbackIfEligibleLocked()) {
            return DisconnectOutcome.CLOUD_FALLBACK_QUEUED;
        }
        if (!inSession || !autoReconnectEnabled) {
            return DisconnectOutcome.IGNORED;
        }
        return scheduleReconnectIfIdleOrConnectedLocked(nowMs);
    }

    public synchronized DisconnectOutcome onDisconnectedScreen(boolean autoReconnectEnabled, long nowMs) {
        boolean wasConnecting = connecting;
        connecting = false;
        if (!wasConnecting || intentionalDisconnect) {
            return DisconnectOutcome.IGNORED;
        }
        if (queueCloudFallbackIfEligibleLocked()) {
            return DisconnectOutcome.CLOUD_FALLBACK_QUEUED;
        }
        if (!inSession || !autoReconnectEnabled) {
            return DisconnectOutcome.IGNORED;
        }
        // Login-phase failures (including after a cloud fallback) never emit play DISCONNECT.
        return scheduleReconnectIfIdleOrConnectedLocked(nowMs);
    }

    /**
     * Atomically consumes a queued one-time cloud fallback, increments the attempt ID
     * (invalidating stale direct probes), and sets {@code connecting = true} so no
     * concurrent auto-reconnect can fire on the same or following tick.
     */
    public synchronized FallbackAction consumeCloudFallback() {
        if (!cloudFallbackPending || connecting || intentionalDisconnect) {
            return null;
        }
        cloudFallbackPending = false;
        if (invite == null || !invite.hasCloud()) {
            return null;
        }
        cloudFallbackAttempted = true;
        directRouteSelected = false;
        joinedCurrentAttempt = false;
        connecting = true;
        attemptId++;
        return new FallbackAction(attemptId, invite, joinKey);
    }

    /**
     * Atomically reserves the next scheduled auto-reconnect slot and marks
     * {@code connecting = true} before the caller launches {@code connectAsync}.
     */
    public synchronized boolean beginAutoReconnect(boolean hasLastWorld, long nowMs) {
        if (connecting || cloudFallbackPending || !canOfferReconnectLocked(hasLastWorld)) {
            return false;
        }
        if (!reconnect.shouldAttemptNow(nowMs)) {
            return false;
        }
        if (!reconnect.onDisconnected(nowMs)) {
            return false;
        }
        connecting = true;
        return true;
    }

    public synchronized void cancelAutoReconnect() {
        cloudFallbackPending = false;
        reconnect.cancel();
    }

    public synchronized void triggerReconnectNow(long nowMs) {
        cloudFallbackPending = false;
        reconnect.triggerImmediate(nowMs);
        // Advance backoff immediately so a fast failure waits instead of tight-looping.
        reconnect.onDisconnected(nowMs);
    }

    /** Clears {@code connecting} if a reserved auto-reconnect could not decode the saved invite. */
    public synchronized void releaseReservedConnect() {
        connecting = false;
    }

    public synchronized boolean canOfferReconnect(boolean hasLastWorld) {
        return canOfferReconnectLocked(hasLastWorld);
    }

    public synchronized boolean isConnecting() {
        return connecting;
    }

    public synchronized boolean isInSession() {
        return inSession;
    }

    public synchronized boolean isCloudFallbackPending() {
        return cloudFallbackPending;
    }

    public synchronized boolean isCloudFallbackAttempted() {
        return cloudFallbackAttempted;
    }

    public synchronized long currentAttemptId() {
        return attemptId;
    }

    public synchronized long reconnectCountdownSeconds(long nowMs) {
        return (reconnect.remainingDelayMs(nowMs) + 999L) / 1000L;
    }

    public synchronized int reconnectAttempt() {
        return reconnect.attempts();
    }

    public synchronized ReconnectPolicy.State reconnectState() {
        return reconnect.state();
    }

    private boolean queueCloudFallbackIfEligibleLocked() {
        if (cloudFallbackPending) {
            return true;
        }
        if (inSession && directRouteSelected && !joinedCurrentAttempt
                && !cloudFallbackAttempted && invite != null && invite.hasCloud()) {
            cloudFallbackPending = true;
            return true;
        }
        return false;
    }

    private DisconnectOutcome scheduleReconnectIfIdleOrConnectedLocked(long nowMs) {
        ReconnectPolicy.State st = reconnect.state();
        if (st == ReconnectPolicy.State.CONNECTED || st == ReconnectPolicy.State.IDLE) {
            return reconnect.onDisconnected(nowMs)
                    ? DisconnectOutcome.RECONNECT_SCHEDULED
                    : DisconnectOutcome.IGNORED;
        }
        return DisconnectOutcome.IGNORED;
    }

    private boolean canOfferReconnectLocked(boolean hasLastWorld) {
        return inSession && !intentionalDisconnect && hasLastWorld
                && reconnect.state() != ReconnectPolicy.State.CANCELLED;
    }
}
