package io.relaylink.compat;

import io.relaylink.protocol.ReconnectPolicy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import link.e4mc.E4mcClient;
import link.e4mc.QuiclimeSession;
import org.jspecify.annotations.Nullable;

/**
 * Built-in free cloud relay bridge backed by MIT-licensed e4mc.
 * Uses exponential backoff ({@link ReconnectPolicy#forHostRelay()}), non-blocking
 * teardown off the game thread, and live session-state guards against stale callbacks.
 */
public final class CloudRelayBridge {
    public enum Status { OFF, CONNECTING, ONLINE, OFFLINE }

    public interface CopyableSession {
        QuiclimeSession relaylink$copy();
    }

    private static final int START_TIMEOUT_TICKS = 30 * 20;
    private static final ReconnectPolicy RETRY_POLICY = ReconnectPolicy.forHostRelay();
    private static final ExecutorService STOP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "relaylink-cloud-stop");
        t.setDaemon(true);
        return t;
    });

    private static volatile @Nullable String domain;
    private static volatile Status status = Status.OFF;
    private static volatile @Nullable QuiclimeSession lastTemplate;
    private static final AtomicInteger TICKS_IN_STATE = new AtomicInteger();

    private CloudRelayBridge() {}

    public static boolean isAvailable() {
        return true;
    }

    public static Status status() {
        return status;
    }

    public static @Nullable String address() {
        return status == Status.ONLINE ? domain : null;
    }

    public static int retryAttempt() {
        return RETRY_POLICY.attempts();
    }

    public static long retryCountdownSeconds() {
        return (RETRY_POLICY.remainingDelayMs(System.currentTimeMillis()) + 999L) / 1000L;
    }

    public static void onDomainAssigned(String assignedDomain) {
        QuiclimeSession relay = E4mcClient.session;
        if (status == Status.OFF || relay == null || relay.state == QuiclimeSession.State.STOPPED
                || assignedDomain == null || assignedDomain.isBlank()) {
            return;
        }
        domain = assignedDomain.trim();
        status = Status.ONLINE;
        TICKS_IN_STATE.set(0);
        RETRY_POLICY.onConnected();
    }

    public static void onError() {
        if (status == Status.OFF) {
            return;
        }
        QuiclimeSession relay = E4mcClient.session;
        // Ignore late error messages emitted by an older stopping session while a fresh one is active.
        if (relay != null && relay.state != QuiclimeSession.State.UNHEALTHY
                && relay.state != QuiclimeSession.State.STOPPED) {
            return;
        }
        domain = null;
        status = Status.OFFLINE;
        TICKS_IN_STATE.set(0);
        RETRY_POLICY.onDisconnected(System.currentTimeMillis());
    }

    public static void activate() {
        domain = null;
        status = Status.CONNECTING;
        TICKS_IN_STATE.set(0);
        RETRY_POLICY.reset();
        QuiclimeSession session = currentOrTemplate();
        if (session != null) {
            lastTemplate = session;
            if (session.state == QuiclimeSession.State.STOPPED || E4mcClient.session == null) {
                startFreshCopy(session);
            }
        }
    }

    public static void tick(boolean active) {
        if (!active) {
            if (status != Status.OFF) {
                stop();
            }
            return;
        }
        QuiclimeSession relay = E4mcClient.session;
        if (relay != null) {
            lastTemplate = relay;
        }
        int ticks = TICKS_IN_STATE.incrementAndGet();
        long now = System.currentTimeMillis();
        boolean failed = relay == null
                || relay.state == QuiclimeSession.State.UNHEALTHY
                || relay.state == QuiclimeSession.State.STOPPED
                || (relay.state == QuiclimeSession.State.STARTING && ticks > START_TIMEOUT_TICKS);

        switch (status) {
            case OFF -> {
                status = Status.CONNECTING;
                TICKS_IN_STATE.set(0);
                RETRY_POLICY.reset();
                QuiclimeSession seed = currentOrTemplate();
                if (seed != null && seed.state != QuiclimeSession.State.STARTING) {
                    startFreshCopy(seed);
                }
            }
            case CONNECTING, ONLINE -> {
                if (failed) {
                    domain = null;
                    status = Status.OFFLINE;
                    TICKS_IN_STATE.set(0);
                    RETRY_POLICY.onDisconnected(now);
                } else if (domain != null && status != Status.ONLINE) {
                    status = Status.ONLINE;
                    TICKS_IN_STATE.set(0);
                    RETRY_POLICY.onConnected();
                }
            }
            case OFFLINE -> {
                if (domain != null && !failed) {
                    status = Status.ONLINE;
                    TICKS_IN_STATE.set(0);
                    RETRY_POLICY.onConnected();
                    return;
                }
                if (RETRY_POLICY.state() == ReconnectPolicy.State.IDLE) {
                    RETRY_POLICY.onDisconnected(now);
                    return;
                }
                QuiclimeSession seed = currentOrTemplate();
                if (seed != null && RETRY_POLICY.shouldAttemptNow(now)) {
                    stopAsync(relay);
                    status = Status.CONNECTING;
                    TICKS_IN_STATE.set(0);
                    startFreshCopy(seed);
                }
            }
        }
    }

    public static void stop() {
        domain = null;
        status = Status.OFF;
        TICKS_IN_STATE.set(0);
        RETRY_POLICY.cancel();
        QuiclimeSession relay = E4mcClient.session;
        if (relay != null) {
            lastTemplate = relay;
            E4mcClient.session = null;
            stopAsync(relay);
        }
    }

    private static @Nullable QuiclimeSession currentOrTemplate() {
        return E4mcClient.session != null ? E4mcClient.session : lastTemplate;
    }

    private static void startFreshCopy(QuiclimeSession template) {
        if (template instanceof CopyableSession copyable) {
            QuiclimeSession next = copyable.relaylink$copy();
            E4mcClient.session = next;
            next.startAsync();
        }
    }

    private static void stopAsync(@Nullable QuiclimeSession session) {
        if (session == null) {
            return;
        }
        STOP_EXECUTOR.execute(() -> {
            try {
                session.stop();
            } catch (Throwable ignored) {
                // Best-effort shutdown off the client tick thread.
            }
        });
    }
}
