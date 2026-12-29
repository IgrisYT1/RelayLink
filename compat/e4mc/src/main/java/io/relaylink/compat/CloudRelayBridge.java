package io.relaylink.compat;

import java.util.concurrent.atomic.AtomicInteger;
import link.e4mc.E4mcClient;
import link.e4mc.QuiclimeSession;
import org.jspecify.annotations.Nullable;

/**
 * Built-in free cloud relay bridge backed by MIT-licensed e4mc.
 * Connects worlds over the internet with zero server setup.
 */
public final class CloudRelayBridge {
    public enum Status { OFF, CONNECTING, ONLINE, OFFLINE }

    public interface CopyableSession {
        QuiclimeSession relaylink$copy();
    }

    private static final int START_TIMEOUT_TICKS = 30 * 20;
    private static final int RETRY_INTERVAL_TICKS = 20 * 20;

    private static volatile @Nullable String domain;
    private static volatile Status status = Status.OFF;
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

    public static void onDomainAssigned(String assignedDomain) {
        if (assignedDomain == null || assignedDomain.isBlank()) {
            return;
        }
        domain = assignedDomain.trim();
        status = Status.ONLINE;
        TICKS_IN_STATE.set(0);
    }

    public static void onError() {
        domain = null;
        status = Status.OFFLINE;
        TICKS_IN_STATE.set(0);
    }

    public static void activate() {
        domain = null;
        status = Status.CONNECTING;
        TICKS_IN_STATE.set(0);
        QuiclimeSession session = E4mcClient.session;
        if (session != null && session.state == QuiclimeSession.State.STOPPED) {
            E4mcClient.session = ((CopyableSession) session).relaylink$copy();
            E4mcClient.session.startAsync();
        }
    }

    public static void tick(boolean active) {
        if (!active) {
            return;
        }
        QuiclimeSession relay = E4mcClient.session;
        int ticks = TICKS_IN_STATE.incrementAndGet();
        boolean failed = relay == null
                || relay.state == QuiclimeSession.State.UNHEALTHY
                || relay.state == QuiclimeSession.State.STOPPED
                || (relay.state == QuiclimeSession.State.STARTING && ticks > START_TIMEOUT_TICKS);

        switch (status) {
            case OFF -> {
                status = Status.CONNECTING;
                TICKS_IN_STATE.set(0);
                if (relay != null && relay.state != QuiclimeSession.State.STARTING) {
                    E4mcClient.session = ((CopyableSession) relay).relaylink$copy();
                    E4mcClient.session.startAsync();
                }
            }
            case CONNECTING, ONLINE -> {
                if (failed) {
                    domain = null;
                    status = Status.OFFLINE;
                    TICKS_IN_STATE.set(0);
                } else if (domain != null && status != Status.ONLINE) {
                    status = Status.ONLINE;
                    TICKS_IN_STATE.set(0);
                }
            }
            case OFFLINE -> {
                if (domain != null && !failed) {
                    status = Status.ONLINE;
                    TICKS_IN_STATE.set(0);
                } else if (relay != null && ticks % RETRY_INTERVAL_TICKS == 0) {
                    relay.stop();
                    E4mcClient.session = ((CopyableSession) relay).relaylink$copy();
                    E4mcClient.session.startAsync();
                }
            }
        }
    }

    public static void stop() {
        domain = null;
        status = Status.OFF;
        TICKS_IN_STATE.set(0);
        QuiclimeSession relay = E4mcClient.session;
        if (relay != null) {
            relay.stop();
            E4mcClient.session = null;
        }
    }
}
