package io.relaylink;

import io.relaylink.compat.PlatformCompat;
import io.relaylink.config.RelayLinkData;
import io.relaylink.mixin.ConnectScreenAccessor;
import io.relaylink.protocol.BrandConfig;
import io.relaylink.protocol.GuestSessionState;
import io.relaylink.protocol.InviteCode;
import io.relaylink.protocol.InviteCode.DirectEndpoint;
import io.relaylink.protocol.Proof;
import io.relaylink.protocol.ReconnectPolicy;
import io.relaylink.protocol.auth.PasswordHandshake;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Hashtable;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.InitialDirContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * Guest-side connection manager that races all direct endpoints (LAN IPv4, global IPv6,
 * public/mapped IPv4) and the SRV-aware cloud relay (e4mc + Dialtone P2P) in parallel by TCP RTT,
 * backed by a synchronized {@link GuestSessionState} with a one-time automatic cloud fallback.
 */
public final class Guest {
    private static final int DIRECT_PROBE_TIMEOUT_MS = 650;
    private static final long RACE_GRACE_MS = 120L;
    private static final int CLOUD_PROBE_TIMEOUT_MS = 1200;
    private static final int DIRECT_PROBE_POOL_SIZE = 8;
    private static final int CLOUD_PROBE_POOL_SIZE = 2;

    private static final AtomicInteger PROBE_THREAD_ID = new AtomicInteger();
    // Separate pools ensure hung direct probes behind NAT/CGNAT never starve the cloud SRV probe.
    private static final ThreadPoolExecutor DIRECT_PROBE_EXECUTOR = createProbePool("relaylink-direct-probe-", DIRECT_PROBE_POOL_SIZE);
    private static final ThreadPoolExecutor CLOUD_PROBE_EXECUTOR = createProbePool("relaylink-cloud-probe-", CLOUD_PROBE_POOL_SIZE);
    private static final ScheduledExecutorService RACE_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relaylink-race-timer");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicReference<@Nullable ScheduledFuture<?>> ACTIVE_GRACE_TASK = new AtomicReference<>();

    private record ProbeResult(@Nullable DirectEndpoint endpoint, boolean isCloud, long rttMs) {}

    private static final GuestSessionState STATE = new GuestSessionState(ReconnectPolicy.forGuestRecovery());
    private static volatile String activeKey = "";
    private static volatile String joinPassword = "";
    private static volatile String lastRouteLabel = "";
    private static volatile long lastRouteRttMs = -1L;

    private Guest() {}

    private static ThreadPoolExecutor createProbePool(String prefix, int size) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                size, size, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, prefix + PROBE_THREAD_ID.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static void cancelActiveGraceTask() {
        ScheduledFuture<?> prev = ACTIVE_GRACE_TASK.getAndSet(null);
        if (prev != null) {
            prev.cancel(false);
        }
    }

    public static String joinPassword() {
        return joinPassword;
    }

    public static void setJoinPassword(String password) {
        joinPassword = password == null ? "" : password;
    }

    public static String lastRouteLabel() {
        return lastRouteLabel;
    }

    public static long lastRouteRttMs() {
        return lastRouteRttMs;
    }

    public static String lastRouteSummary() {
        if (lastRouteLabel.isEmpty()) {
            return "";
        }
        return lastRouteRttMs >= 0
                ? lastRouteLabel + " (" + lastRouteRttMs + " ms)"
                : lastRouteLabel;
    }

    public static void join(Minecraft client, Screen parent, InviteCode code, boolean preferDirect) {
        String rejoinKey = Proof.rejoinKey(code.secret(), client.getUser().getName());
        String label = code.hasCloud() && code.hasDirect()
                ? "Auto (" + code.directEndpoints().size() + " direct + Cloud)"
                : code.hasCloud() ? "Cloud Relay"
                : "Direct " + code.directHost();
        RelayLinkData.setLastWorld(new RelayLinkData.LastWorld(
                code.encode(),
                rejoinKey,
                label,
                System.currentTimeMillis()));
        connectAsync(client, parent, code, code.secret(), preferDirect, true);
    }

    /** Manual rejoin triggered by the player: resets retry counter. */
    public static void rejoinLast(Minecraft client, Screen parent) {
        RelayLinkData.LastWorld last = RelayLinkData.lastWorld();
        if (last == null) {
            return;
        }
        Optional<InviteCode> parsed = InviteCode.decode(last.inviteEncoded());
        if (parsed.isEmpty()) {
            return;
        }
        connectAsync(client, parent, parsed.get(), last.rejoinKey(), true, true);
    }

    public static void markIntentionalDisconnect() {
        cancelActiveGraceTask();
        STATE.markIntentionalDisconnect();
    }

    public static void onJoinedWorld() {
        cancelActiveGraceTask();
        STATE.onJoinedWorld();
    }

    public static void onUnexpectedDisconnect() {
        cancelActiveGraceTask();
        STATE.onUnexpectedDisconnect(RelayLinkData.permissions().autoReconnect(), System.currentTimeMillis());
    }

    public static boolean canOfferReconnect() {
        return STATE.canOfferReconnect(RelayLinkData.lastWorld() != null);
    }

    public static void cancelAutoReconnect() {
        cancelActiveGraceTask();
        STATE.cancelAutoReconnect();
    }

    public static void onDisconnectedScreen() {
        cancelActiveGraceTask();
        // Also handle login-phase failures (which show DisconnectedScreen without firing play DISCONNECT).
        STATE.onDisconnectedScreen(RelayLinkData.permissions().autoReconnect(), System.currentTimeMillis());
    }

    public static void triggerReconnectNow(Minecraft client, Screen parent) {
        RelayLinkData.LastWorld last = RelayLinkData.lastWorld();
        if (last == null) {
            return;
        }
        Optional<InviteCode> parsed = InviteCode.decode(last.inviteEncoded());
        if (parsed.isEmpty()) {
            return;
        }
        cancelActiveGraceTask();
        STATE.triggerReconnectNow(System.currentTimeMillis());
        connectAsync(client, parent, parsed.get(), last.rejoinKey(), true, false);
    }

    public static void tickAutoReconnect(Minecraft client) {
        updateInGamePing(client);
        if (!(PlatformCompat.getScreen(client) instanceof DisconnectedScreen disconnected)) {
            return;
        }
        GuestSessionState.FallbackAction fallback = STATE.consumeCloudFallback();
        if (fallback != null) {
            cancelActiveGraceTask();
            connectCloud(client, disconnected, fallback.invite(), fallback.joinKey(), -1L, fallback.attemptId());
            return;
        }
        RelayLinkData.LastWorld last = RelayLinkData.lastWorld();
        if (last == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!STATE.beginAutoReconnect(true, now)) {
            return;
        }
        Optional<InviteCode> parsed = InviteCode.decode(last.inviteEncoded());
        if (parsed.isEmpty()) {
            STATE.releaseReservedConnect();
            return;
        }
        connectAsync(client, disconnected, parsed.get(), last.rejoinKey(), true, false);
    }

    public static long reconnectCountdownSeconds() {
        return STATE.reconnectCountdownSeconds(System.currentTimeMillis());
    }

    public static int reconnectAttempt() {
        return STATE.reconnectAttempt();
    }

    /** Replaces the pre-join TCP estimate with the real round trip to the host. */
    private static void updateInGamePing(Minecraft client) {
        if (!STATE.isInSession() || client.player == null || client.getConnection() == null) {
            return;
        }
        var info = client.getConnection().getPlayerInfo(client.player.getUUID());
        if (info != null && info.getLatency() > 0) {
            lastRouteRttMs = info.getLatency();
        }
    }

    private static void connectAsync(
            Minecraft client, Screen parent, InviteCode code, String key, boolean preferDirect, boolean resetPolicy) {
        cancelActiveGraceTask();
        final long attemptId = STATE.startAttempt(code, key, resetPolicy);
        lastRouteLabel = "Probing...";
        lastRouteRttMs = -1L;

        if (!preferDirect && code.hasCloud()) {
            client.execute(() -> connectCloud(client, parent, code, key, -1L, attemptId));
            return;
        }

        List<DirectEndpoint> candidates = filterCandidates(code);
        if (candidates.isEmpty()) {
            if (code.hasCloud()) {
                client.execute(() -> connectCloud(client, parent, code, key, -1L, attemptId));
            } else if (code.hasDirect()) {
                DirectEndpoint only = code.directEndpoints().get(0);
                client.execute(() -> connectDirect(client, parent, only, -1L, key, attemptId));
            } else if (STATE.isCurrentAttempt(attemptId)) {
                lastRouteLabel = "";
                STATE.clearConnectingIfIdle(attemptId);
            }
            return;
        }

        if (candidates.size() == 1 && !code.hasCloud()) {
            DirectEndpoint only = candidates.get(0);
            client.execute(() -> connectDirect(client, parent, only, -1L, key, attemptId));
            return;
        }

        // Race every direct endpoint AND the SRV-resolved cloud relay in parallel by RTT.
        // Once the first route responds, wait at most 120ms for a faster sibling before connecting.
        int totalProbes = candidates.size() + (code.hasCloud() ? 1 : 0);
        AtomicReference<@Nullable ProbeResult> bestRef = new AtomicReference<>();
        AtomicInteger remaining = new AtomicInteger(totalProbes);
        AtomicBoolean graceScheduled = new AtomicBoolean(false);
        AtomicReference<@Nullable ScheduledFuture<?>> localGraceRef = new AtomicReference<>();
        CompletableFuture<@Nullable ProbeResult> winner = new CompletableFuture<>();

        Runnable finishEarlyIfDone = () -> {
            if (remaining.decrementAndGet() == 0) {
                ScheduledFuture<?> task = localGraceRef.getAndSet(null);
                if (task != null) {
                    ACTIVE_GRACE_TASK.compareAndSet(task, null);
                    task.cancel(false);
                }
                winner.complete(bestRef.get());
            }
        };

        Runnable scheduleGraceOnce = () -> {
            if (graceScheduled.compareAndSet(false, true) && STATE.isCurrentAttempt(attemptId)) {
                ScheduledFuture<?> task = RACE_TIMER.schedule(() -> {
                    ScheduledFuture<?> current = localGraceRef.getAndSet(null);
                    if (current != null) {
                        ACTIVE_GRACE_TASK.compareAndSet(current, null);
                    }
                    winner.complete(bestRef.get());
                }, RACE_GRACE_MS, TimeUnit.MILLISECONDS);
                localGraceRef.set(task);
                ScheduledFuture<?> prev = ACTIVE_GRACE_TASK.getAndSet(task);
                if (prev != null) {
                    prev.cancel(false);
                }
                if (!STATE.isCurrentAttempt(attemptId) || winner.isDone()) {
                    if (ACTIVE_GRACE_TASK.compareAndSet(task, null)) {
                        task.cancel(false);
                    }
                }
            }
        };

        for (DirectEndpoint ep : candidates) {
            DIRECT_PROBE_EXECUTOR.execute(() -> {
                try {
                    if (!STATE.isCurrentAttempt(attemptId)) {
                        return;
                    }
                    ProbeResult res = probeEndpoint(ep, DIRECT_PROBE_TIMEOUT_MS);
                    if (res != null && STATE.isCurrentAttempt(attemptId)) {
                        bestRef.updateAndGet(prev -> (prev == null || res.rttMs() < prev.rttMs()) ? res : prev);
                        scheduleGraceOnce.run();
                    }
                } finally {
                    finishEarlyIfDone.run();
                }
            });
        }

        if (code.hasCloud()) {
            CLOUD_PROBE_EXECUTOR.execute(() -> {
                try {
                    if (!STATE.isCurrentAttempt(attemptId)) {
                        return;
                    }
                    ProbeResult res = probeCloudEndpoint(code.cloudDomain(), CLOUD_PROBE_TIMEOUT_MS);
                    if (res != null && STATE.isCurrentAttempt(attemptId)) {
                        bestRef.updateAndGet(prev -> (prev == null || res.rttMs() < prev.rttMs()) ? res : prev);
                        scheduleGraceOnce.run();
                    }
                } finally {
                    finishEarlyIfDone.run();
                }
            });
        }

        winner.thenAccept(best -> client.execute(() -> {
            if (!STATE.isCurrentAttempt(attemptId)) {
                return;
            }
            if (best != null && !best.isCloud() && best.endpoint() != null) {
                connectDirect(client, parent, best.endpoint(), best.rttMs(), key, attemptId);
            } else if (best != null && best.isCloud() && code.hasCloud()) {
                connectCloud(client, parent, code, key, best.rttMs(), attemptId);
            } else if (code.hasCloud()) {
                connectCloud(client, parent, code, key, -1L, attemptId);
            } else {
                connectDirect(client, parent, candidates.get(0), -1L, key, attemptId);
            }
        }));
    }

    private static List<DirectEndpoint> filterCandidates(InviteCode code) {
        if (!code.hasDirect()) {
            return List.of();
        }
        List<DirectEndpoint> out = new ArrayList<>(code.directEndpoints().size());
        for (DirectEndpoint ep : code.directEndpoints()) {
            String raw = ep.rawHost();
            if (code.hasCloud() && ("127.0.0.1".equals(raw) || "::1".equals(raw) || "localhost".equalsIgnoreCase(raw))) {
                continue;
            }
            out.add(ep);
        }
        return out;
    }

    private static void connectDirect(
            Minecraft client, Screen parent, DirectEndpoint ep, long rttMs, String key, long attemptId) {
        if (!STATE.beginRouteConnect(attemptId, true)) {
            return;
        }
        String addr = ep.formattedAddress();
        activeKey = key;
        lastRouteLabel = classifyEndpoint(ep);
        lastRouteRttMs = rttMs;
        RelayLinkMod.LOGGER.info("Connecting via {} route to {} (rtt={}ms)",
                lastRouteLabel, addr, rttMs >= 0 ? rttMs : "?");
        ServerData data = new ServerData(BrandConfig.BRAND_NAME, addr, ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(addr), data, false, null);
    }

    private static void connectCloud(
            Minecraft client, Screen parent, InviteCode code, String key, long rttMs, long attemptId) {
        if (!STATE.beginRouteConnect(attemptId, false)) {
            return;
        }
        String target = code.cloudDomain();
        activeKey = key;
        lastRouteLabel = "CLOUD";
        lastRouteRttMs = rttMs;
        RelayLinkMod.LOGGER.info("Connecting via CLOUD RELAY (e4mc/Dialtone P2P) to {} (rtt={}ms)",
                target, rttMs >= 0 ? rttMs : "?");
        if (rttMs < 0) {
            measureCloudRttAsync(target, attemptId);
        }
        ServerData data = new ServerData(BrandConfig.BRAND_NAME, target, ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(target), data, false, null);
    }

    private static void measureCloudRttAsync(String domain, long attemptId) {
        if (domain == null || domain.isBlank()) {
            return;
        }
        CLOUD_PROBE_EXECUTOR.execute(() -> {
            if (!STATE.isCurrentAttempt(attemptId)) {
                return;
            }
            ProbeResult result = probeCloudEndpoint(domain, CLOUD_PROBE_TIMEOUT_MS);
            if (result != null && STATE.isCurrentAttempt(attemptId) && "CLOUD".equals(lastRouteLabel)) {
                lastRouteRttMs = result.rttMs();
            }
        });
    }

    private static @Nullable ProbeResult probeCloudEndpoint(String domain, int timeoutMs) {
        if (domain == null || domain.isBlank()) {
            return null;
        }
        String host = domain.trim();
        int port = 25565;
        boolean explicitPort = false;
        int colon = host.lastIndexOf(':');
        if (colon > 0 && !host.endsWith("]")) {
            try {
                port = Integer.parseInt(host.substring(colon + 1));
                host = host.substring(0, colon);
                explicitPort = true;
            } catch (NumberFormatException ignored) {
                // Keep full hostname and resolve Minecraft SRV record below.
            }
        }
        if (!explicitPort) {
            String[] srv = resolveMinecraftSrv(host);
            if (srv != null) {
                host = srv[0];
                port = Integer.parseInt(srv[1]);
            }
        }
        long rtt = measureTcpRttMs(host, port, timeoutMs);
        return rtt >= 0 ? new ProbeResult(null, true, rtt) : null;
    }

    private static @Nullable String[] resolveMinecraftSrv(String domain) {
        try {
            Hashtable<String, String> env = new Hashtable<>();
            env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
            env.put("com.sun.jndi.dns.timeout.initial", "700");
            env.put("com.sun.jndi.dns.timeout.retries", "1");
            InitialDirContext ctx = new InitialDirContext(env);
            try {
                Attributes attrs = ctx.getAttributes("_minecraft._tcp." + domain, new String[]{"SRV"});
                Attribute srv = attrs != null ? attrs.get("SRV") : null;
                if (srv != null && srv.size() > 0) {
                    String[] parts = srv.get(0).toString().trim().split("\\s+");
                    if (parts.length >= 4) {
                        int port = Integer.parseInt(parts[2]);
                        String target = parts[3].endsWith(".")
                                ? parts[3].substring(0, parts[3].length() - 1)
                                : parts[3];
                        if (!target.isBlank() && port >= 1 && port <= 65535) {
                            return new String[]{target, Integer.toString(port)};
                        }
                    }
                }
            } finally {
                ctx.close();
            }
        } catch (Throwable ignored) {
            // Fall back to direct domain:25565 probe.
        }
        return null;
    }

    private static @Nullable ProbeResult probeEndpoint(DirectEndpoint ep, int timeoutMs) {
        long rtt = measureTcpRttMs(ep.rawHost(), ep.port(), timeoutMs);
        if (rtt < 0) {
            return null;
        }
        return new ProbeResult(ep, false, rtt);
    }

    private static long measureTcpRttMs(String host, int port, int timeoutMs) {
        final InetSocketAddress target;
        try {
            // Resolve DNS outside the RTT timer so a cold lookup never penalizes the faster route.
            target = new InetSocketAddress(java.net.InetAddress.getByName(host), port);
        } catch (IOException e) {
            return -1L;
        }
        long startNs = System.nanoTime();
        try (Socket s = new Socket()) {
            s.setTcpNoDelay(true);
            s.connect(target, timeoutMs);
            return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        } catch (IOException e) {
            return -1L;
        }
    }

    private static String classifyEndpoint(DirectEndpoint ep) {
        if (ep.isIpv6()) {
            return "DIRECT IPv6";
        }
        String raw = ep.rawHost();
        if (raw.startsWith("192.168.") || raw.startsWith("10.") || isPrivate172(raw)) {
            return "LAN";
        }
        return "DIRECT IPv4";
    }

    private static boolean isPrivate172(String ipv4) {
        if (!ipv4.startsWith("172.")) {
            return false;
        }
        int secondDot = ipv4.indexOf('.', 4);
        if (secondDot < 0) {
            return false;
        }
        try {
            int octet = Integer.parseInt(ipv4.substring(4, secondDot));
            return octet >= 16 && octet <= 31;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    public static void register() {
        ClientLoginNetworking.registerGlobalReceiver(LoginGate.CHALLENGE, (client, login, buf, callbacks) -> {
            final int version;
            final byte[] nonce;
            final boolean pwRequired;
            final byte[] pwNonce;
            String hostMcVersion = "";
            String hostModVersion = "";
            try {
                version = buf.readVarInt();
                nonce = buf.readByteArray(64);
                pwRequired = buf.isReadable() && buf.readBoolean();
                pwNonce = (pwRequired && buf.isReadable()) ? buf.readByteArray(64) : new byte[0];
                if (buf.isReadable()) {
                    hostMcVersion = buf.readUtf(64);
                }
                if (buf.isReadable()) {
                    hostModVersion = buf.readUtf(64);
                }
            } catch (RuntimeException e) {
                RelayLinkMod.LOGGER.warn("RelayLink: ignoring malformed login challenge packet", e);
                return CompletableFuture.completedFuture(null);
            }

            if (version != BrandConfig.LOGIN_PROTOCOL_VERSION) {
                final String msg = !hostMcVersion.isEmpty() || !hostModVersion.isEmpty()
                        ? "Version mismatch! Host uses " + BrandConfig.BRAND_NAME
                                + (hostModVersion.isEmpty() ? "" : " v" + hostModVersion)
                                + (hostMcVersion.isEmpty() ? "" : " (MC " + hostMcVersion + ")")
                                + ", you have v" + BrandConfig.MOD_VERSION + "."
                        : "Version mismatch! Update " + BrandConfig.BRAND_NAME + " to match the host.";
                client.execute(() -> {
                    if (PlatformCompat.getScreen(client) instanceof ConnectScreen screen) {
                        ((ConnectScreenAccessor) screen).relaylink$setStatus(Component.literal(msg));
                    }
                    PlatformCompat.addChatMessage(client, Component.literal("[RelayLink] " + msg));
                });
                return CompletableFuture.completedFuture(null);
            }

            FriendlyByteBuf reply = PlatformCompat.createBuf();
            reply.writeByteArray(Proof.answer(activeKey, nonce, client.getUser().getName()));
            if (pwRequired && pwNonce.length == PasswordHandshake.NONCE_LEN && !joinPassword.isEmpty()) {
                char[] pwChars = joinPassword.toCharArray();
                try {
                    reply.writeByteArray(PasswordHandshake.responseFor(pwChars, pwNonce));
                } finally {
                    Arrays.fill(pwChars, '\0');
                }
            } else {
                reply.writeByteArray(new byte[0]);
            }
            return CompletableFuture.completedFuture(reply);
        });

        ClientLoginNetworking.registerGlobalReceiver(LoginGate.WAITING, (client, login, buf, callbacks) -> {
            client.execute(() -> {
                if (PlatformCompat.getScreen(client) instanceof ConnectScreen screen) {
                    ((ConnectScreenAccessor) screen).relaylink$setStatus(
                            Component.translatable("relaylink.join.waiting"));
                }
            });
            return CompletableFuture.completedFuture(PlatformCompat.emptyBuf());
        });
    }
}
