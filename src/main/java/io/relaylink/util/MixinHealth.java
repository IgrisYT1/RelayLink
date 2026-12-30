package io.relaylink.util;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight runtime registry recording which optional ({@code require = 0}) mixins
 * have actively fired in this Minecraft / e4mc version. Reported by {@code /relaylink doctor}
 * so silent upstream method renames are easy to spot.
 */
public final class MixinHealth {
    private static final Set<String> APPLIED = ConcurrentHashMap.newKeySet();

    private MixinHealth() {}

    public static void markApplied(String id) {
        if (id != null && !id.isBlank()) {
            APPLIED.add(id);
        }
    }

    public static String summary() {
        if (APPLIED.isEmpty()) {
            return "none observed yet (join/host a world first)";
        }
        return String.join(", ", new TreeSet<>(APPLIED));
    }
}
