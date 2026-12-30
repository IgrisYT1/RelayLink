package io.relaylink.protocol.auth;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe password verification gate using salted HMAC challenge-response,
 * per-peer failure throttling, and bounded concurrent handshakes.
 */
public final class PasswordAuthGate {
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_FAILURES_PER_WINDOW = 5;
    private static final int MAX_CONCURRENT_HANDSHAKES = 16;
    private static final int MAX_TRACKED_PEERS = 512;

    private final char[] expectedPassword;
    private final long expiresAtMs;
    private final Map<String, Attempts> failures = new ConcurrentHashMap<>();
    private final AtomicInteger activeHandshakes = new AtomicInteger();
    private volatile boolean destroyed;

    private static final class Attempts {
        long windowStartMs;
        int count;
    }

    public PasswordAuthGate(char[] password) {
        this(password, 0L);
    }

    public PasswordAuthGate(char[] password, long expiresAtMs) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("password is empty");
        }
        this.expectedPassword = password.clone();
        this.expiresAtMs = expiresAtMs;
    }

    public boolean isExpired() {
        return expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs;
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    public byte[] expectedResponse(byte[] nonce) {
        synchronized (expectedPassword) {
            if (destroyed || isExpired()) {
                return new byte[PasswordHandshake.RESPONSE_LEN];
            }
            return PasswordHandshake.responseFor(expectedPassword, nonce);
        }
    }

    /** Verifies a peer's HMAC response in constant time and updates failure throttling. */
    public boolean verify(String peerKey, byte[] nonce, byte[] actualResponse) {
        if (destroyed || isExpired() || nonce == null || nonce.length != PasswordHandshake.NONCE_LEN
                || actualResponse == null || actualResponse.length != PasswordHandshake.RESPONSE_LEN) {
            recordFailure(peerKey);
            return false;
        }
        byte[] expected = expectedResponse(nonce);
        boolean ok = !destroyed && !isExpired() && PasswordHandshake.constantTimeEquals(expected, actualResponse);
        Arrays.fill(expected, (byte) 0);
        if (ok) {
            recordSuccess(peerKey);
        } else {
            recordFailure(peerKey);
        }
        return ok;
    }

    public boolean canAttempt(String peerKey) {
        if (destroyed || isExpired()) {
            return false;
        }
        return allow(peerKey);
    }

    public boolean tryEnterHandshake(String peerKey) {
        if (destroyed || isExpired() || !allow(peerKey)) {
            return false;
        }
        int active = activeHandshakes.incrementAndGet();
        if (active > MAX_CONCURRENT_HANDSHAKES) {
            activeHandshakes.decrementAndGet();
            return false;
        }
        return true;
    }

    public void exitHandshake() {
        activeHandshakes.updateAndGet(v -> Math.max(0, v - 1));
    }

    private boolean allow(String peerKey) {
        String key = peerKey == null ? "unknown" : peerKey;
        long now = System.currentTimeMillis();
        Attempts a = failures.get(key);
        if (a == null) {
            return true;
        }
        synchronized (a) {
            if (now - a.windowStartMs > WINDOW_MS) {
                a.windowStartMs = now;
                a.count = 0;
            }
            return a.count < MAX_FAILURES_PER_WINDOW;
        }
    }

    public void recordFailure(String peerKey) {
        String key = peerKey == null ? "unknown" : peerKey;
        long now = System.currentTimeMillis();
        Attempts a = failures.computeIfAbsent(key, k -> new Attempts());
        synchronized (a) {
            if (now - a.windowStartMs > WINDOW_MS) {
                a.windowStartMs = now;
                a.count = 0;
            }
            a.count++;
        }
        if (failures.size() > MAX_TRACKED_PEERS) {
            failures.entrySet().removeIf(e -> now - e.getValue().windowStartMs > WINDOW_MS * 2);
            if (failures.size() > MAX_TRACKED_PEERS * 2) {
                int toDrop = failures.size() - MAX_TRACKED_PEERS;
                var it = failures.entrySet().iterator();
                while (it.hasNext() && toDrop > 0) {
                    Map.Entry<String, Attempts> e = it.next();
                    if (!key.equals(e.getKey())) {
                        it.remove();
                        toDrop--;
                    }
                }
            }
        }
    }

    public void recordSuccess(String peerKey) {
        // Keep recent failure count so a lucky guess cannot immediately reset throttling.
    }

    public void destroy() {
        synchronized (expectedPassword) {
            destroyed = true;
            Arrays.fill(expectedPassword, '\0');
        }
        failures.clear();
    }
}
