package io.relaylink.mixin.e4mc;

import io.netty.bootstrap.AbstractBootstrap;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelOption;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import link.e4mc.QuiclimeSession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Latency & stability optimizations for e4mc's QUIC/Dialtone sessions:
 * <ul>
 *   <li>Reuses a single {@link HttpClient} with a 4s connect timeout instead of allocating per call.</li>
 *   <li>Caches and RTT-sorts {@code relaymap.json} so Dialtone prefers the lowest-ping Iroh relay.</li>
 *   <li>Requests 2 MB UDP {@code SO_RCVBUF}/{@code SO_SNDBUF} on the QUIC socket to prevent burst drops.</li>
 * </ul>
 */
@Mixin(value = QuiclimeSession.class, remap = false)
public abstract class E4mcQuiclimeTuningMixin {
    @Unique
    private static final int RELAYLINK$UDP_BUFFER_BYTES = 2 * 1024 * 1024;
    @Unique
    private static final long RELAYLINK$RELAYMAP_TTL_MS = 5 * 60_000L;
    @Unique
    private static final int RELAYLINK$RELAY_PROBE_TIMEOUT_MS = 450;

    @Unique
    private static final HttpClient RELAYLINK$HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Unique
    private static final AtomicInteger RELAYLINK$PROBE_ID = new AtomicInteger();
    @Unique
    private static final ExecutorService RELAYLINK$PROBE_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "relaylink-e4mc-relay-probe-" + RELAYLINK$PROBE_ID.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    @Unique
    private static volatile String[] relaylink$cachedRelayMap;
    @Unique
    private static volatile long relaylink$cachedRelayMapAtMs;

    @Redirect(
            method = "getRelay",
            at = @At(value = "INVOKE", target = "Ljava/net/http/HttpClient;newHttpClient()Ljava/net/http/HttpClient;"),
            require = 0
    )
    private static HttpClient relaylink$reuseHttpForBroker() {
        return RELAYLINK$HTTP;
    }

    @Redirect(
            method = "getRelayMap",
            at = @At(value = "INVOKE", target = "Ljava/net/http/HttpClient;newHttpClient()Ljava/net/http/HttpClient;"),
            require = 0
    )
    private static HttpClient relaylink$reuseHttpForRelayMap() {
        return RELAYLINK$HTTP;
    }

    @Inject(method = "getRelayMap", at = @At("HEAD"), cancellable = true, require = 0)
    private static void relaylink$returnCachedRelayMap(CallbackInfoReturnable<String[]> cir) {
        String[] cached = relaylink$cachedRelayMap;
        if (cached != null && cached.length > 0
                && (System.currentTimeMillis() - relaylink$cachedRelayMapAtMs) < RELAYLINK$RELAYMAP_TTL_MS) {
            cir.setReturnValue(cached.clone());
        }
    }

    @Inject(method = "getRelayMap", at = @At("RETURN"), cancellable = true, require = 0)
    private static void relaylink$sortRelayMapByRtt(CallbackInfoReturnable<String[]> cir) {
        String[] relays = cir.getReturnValue();
        if (relays == null || relays.length <= 1) {
            return;
        }
        List<CompletableFuture<long[]>> tasks = new ArrayList<>(relays.length);
        for (int i = 0; i < relays.length; i++) {
            final int idx = i;
            final String url = relays[i];
            tasks.add(CompletableFuture.supplyAsync(
                    () -> new long[]{idx, relaylink$probeRelayRttMs(url)},
                    RELAYLINK$PROBE_POOL));
        }
        List<long[]> results = new ArrayList<>(relays.length);
        for (CompletableFuture<long[]> task : tasks) {
            results.add(task.join());
        }
        results.sort(Comparator.comparingLong(r -> r[1]));
        String[] sorted = new String[relays.length];
        for (int i = 0; i < results.size(); i++) {
            sorted[i] = relays[(int) results.get(i)[0]];
        }
        relaylink$cachedRelayMap = sorted;
        relaylink$cachedRelayMapAtMs = System.currentTimeMillis();
        cir.setReturnValue(sorted.clone());
    }

    @Redirect(
            method = "start",
            at = @At(value = "INVOKE",
                    target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;"),
            require = 0
    )
    private AbstractBootstrap<?, ?> relaylink$tuneQuicUdpBuffers(Bootstrap bootstrap, ChannelHandler handler) {
        return bootstrap
                .option(ChannelOption.SO_RCVBUF, RELAYLINK$UDP_BUFFER_BYTES)
                .option(ChannelOption.SO_SNDBUF, RELAYLINK$UDP_BUFFER_BYTES)
                .handler(handler);
    }

    @Unique
    private static long relaylink$probeRelayRttMs(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return Long.MAX_VALUE;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return Long.MAX_VALUE;
            }
            int port = uri.getPort();
            if (port <= 0) {
                port = "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
            }
            long startNs = System.nanoTime();
            try (Socket s = new Socket()) {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(host, port), RELAYLINK$RELAY_PROBE_TIMEOUT_MS);
                return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            }
        } catch (Throwable ignored) {
            return Long.MAX_VALUE;
        }
    }
}
