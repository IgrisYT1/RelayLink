package io.relaylink.compat;

import org.jspecify.annotations.Nullable;

/**
 * Stub CloudRelayBridge for Minecraft versions without a bundled e4mc release (e.g. 26.4.1).
 * Direct / LAN mode remains active until an e4mc release is available for that version.
 */
public final class CloudRelayBridge {
    public enum Status { OFF, CONNECTING, ONLINE, OFFLINE }

    private CloudRelayBridge() {}

    public static boolean isAvailable() {
        return false;
    }

    public static Status status() {
        return Status.OFF;
    }

    public static @Nullable String address() {
        return null;
    }

    public static int retryAttempt() {
        return 0;
    }

    public static long retryCountdownSeconds() {
        return 0L;
    }

    public static void activate() {}

    public static void tick(boolean active) {}

    public static void stop() {}
}
