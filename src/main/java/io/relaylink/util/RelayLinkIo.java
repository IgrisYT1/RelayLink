package io.relaylink.util;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Shared lightweight background resources for RelayLink:
 * <ul>
 *   <li>One single-threaded daemon {@link ScheduledExecutorService} for debounced config & cache writes.</li>
 *   <li>One shared {@link HttpClient} for Mojang API lookups (UUID & skin caches share TLS connections).</li>
 *   <li>One JVM shutdown hook that flushes any pending debounced writes cleanly on exit.</li>
 * </ul>
 * Note: {@code PortMapper} intentionally keeps its own {@code Redirect.NEVER} {@link HttpClient}
 * for strict UPnP SSRF isolation.
 */
public final class RelayLinkIo {
    private static final ScheduledExecutorService IO_WRITER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relaylink-io-writer");
        t.setDaemon(true);
        return t;
    });

    private static final HttpClient MOJANG_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final List<Runnable> FLUSH_HOOKS = new CopyOnWriteArrayList<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Runnable hook : FLUSH_HOOKS) {
                try {
                    hook.run();
                } catch (Throwable ignored) {
                    // Best-effort flush on JVM shutdown.
                }
            }
        }, "relaylink-shutdown-flush"));
    }

    private RelayLinkIo() {}

    public static ScheduledExecutorService ioWriter() {
        return IO_WRITER;
    }

    public static HttpClient mojangHttpClient() {
        return MOJANG_HTTP;
    }

    public static void registerFlushHook(Runnable flushTask) {
        if (flushTask != null) {
            FLUSH_HOOKS.add(flushTask);
        }
    }
}
