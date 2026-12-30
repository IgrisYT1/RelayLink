package io.relaylink.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.relaylink.protocol.GuestSessionState.DisconnectOutcome;
import io.relaylink.protocol.GuestSessionState.FallbackAction;
import io.relaylink.protocol.InviteCode.DirectEndpoint;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GuestSessionStateTest {
    private static InviteCode hybridInvite() {
        return new InviteCode(
                "0123456789abcdef",
                "alpha.e4mc.link",
                List.of(new DirectEndpoint("192.168.1.10", 25565)));
    }

    @Test
    void directLoginFailureFallsBackOnceAndSchedulesReconnectIfCloudAlsoFails() {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-1", true);
        assertTrue(state.beginRouteConnect(a1, true));

        // Direct login fails -> DisconnectedScreen queues cloud fallback.
        assertEquals(DisconnectOutcome.CLOUD_FALLBACK_QUEUED, state.onDisconnectedScreen(true, 1000L));
        assertTrue(state.isCloudFallbackPending());

        // Consuming fallback sets connecting=true and rotates attemptId atomically.
        FallbackAction fallback = state.consumeCloudFallback();
        assertNotNull(fallback);
        assertNotEquals(a1, fallback.attemptId());
        assertFalse(state.isCurrentAttempt(a1));
        assertTrue(state.isConnecting());
        assertFalse(state.beginAutoReconnect(true, 999_999L));

        // Cloud login also fails -> must NOT fall back again, must schedule auto-reconnect.
        assertTrue(state.beginRouteConnect(fallback.attemptId(), false));
        assertEquals(DisconnectOutcome.RECONNECT_SCHEDULED, state.onDisconnectedScreen(true, 2000L));
        assertFalse(state.isCloudFallbackPending());
        assertTrue(state.isCloudFallbackAttempted());
        assertEquals(ReconnectPolicy.State.RECONNECTING, state.reconnectState());
        assertEquals(1, state.reconnectAttempt());
    }

    @Test
    void playDisconnectThenDisconnectedScreenDoesNotDoubleAdvanceBackoff() {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-2", true);
        assertTrue(state.beginRouteConnect(a1, true));
        state.onJoinedWorld();

        assertEquals(DisconnectOutcome.RECONNECT_SCHEDULED, state.onUnexpectedDisconnect(true, 1000L));
        assertEquals(1, state.reconnectAttempt());

        // DisconnectedScreen.init() follows play DISCONNECT and must be ignored.
        assertEquals(DisconnectOutcome.IGNORED, state.onDisconnectedScreen(true, 1050L));
        assertEquals(1, state.reconnectAttempt());
    }

    @Test
    void triggerReconnectNowFollowedByLoginFailureKeepsSingleBackoffStep() {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-3", true);
        assertTrue(state.beginRouteConnect(a1, false));
        state.onJoinedWorld();
        assertEquals(DisconnectOutcome.RECONNECT_SCHEDULED, state.onUnexpectedDisconnect(true, 1000L));

        state.triggerReconnectNow(2000L);
        int attemptsAfterTrigger = state.reconnectAttempt();
        long a2 = state.startAttempt(hybridInvite(), "rejoin-key", false);
        assertTrue(state.beginRouteConnect(a2, false));

        // Failure while already in RECONNECTING keeps the existing backoff timer instead of double-counting.
        assertEquals(DisconnectOutcome.IGNORED, state.onDisconnectedScreen(true, 2100L));
        assertEquals(attemptsAfterTrigger, state.reconnectAttempt());
    }

    @Test
    void intentionalDisconnectInvalidatesInFlightAttemptAndFallback() {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-4", true);
        assertTrue(state.beginRouteConnect(a1, true));
        assertEquals(DisconnectOutcome.CLOUD_FALLBACK_QUEUED, state.onDisconnectedScreen(true, 1000L));

        state.markIntentionalDisconnect();
        assertFalse(state.isCurrentAttempt(a1));
        assertFalse(state.beginRouteConnect(a1, true));
        assertNull(state.consumeCloudFallback());
        assertFalse(state.canOfferReconnect(true));
    }

    @Test
    void autoReconnectReservationReleasesCleanlyOnMissingInvite() {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-5", true);
        assertTrue(state.beginRouteConnect(a1, false));
        state.onJoinedWorld();
        assertEquals(DisconnectOutcome.RECONNECT_SCHEDULED, state.onUnexpectedDisconnect(true, 1000L));

        assertFalse(state.beginAutoReconnect(true, 1500L));
        assertTrue(state.beginAutoReconnect(true, 2000L));
        assertTrue(state.isConnecting());
        // A second concurrent tick must not reserve again.
        assertFalse(state.beginAutoReconnect(true, 9999L));

        state.releaseReservedConnect();
        assertFalse(state.isConnecting());
    }

    @Test
    void concurrentFallbackConsumptionHappensExactlyOnce() throws Exception {
        GuestSessionState state = new GuestSessionState(new ReconnectPolicy(1000L, 10_000L, 5));
        long a1 = state.startAttempt(hybridInvite(), "secret-6", true);
        assertTrue(state.beginRouteConnect(a1, true));
        assertEquals(DisconnectOutcome.CLOUD_FALLBACK_QUEUED, state.onDisconnectedScreen(true, 1000L));

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger fallbackWins = new AtomicInteger();
        AtomicInteger reconnectWins = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (state.consumeCloudFallback() != null) {
                        fallbackWins.incrementAndGet();
                    }
                    if (state.beginAutoReconnect(true, 999_999L)) {
                        reconnectWins.incrementAndGet();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, fallbackWins.get());
        assertEquals(0, reconnectWins.get());
    }
}
