package io.relaylink;

import io.relaylink.compat.PlatformCompat;
import io.relaylink.config.RelayLinkData;
import io.relaylink.mixin.ConnectScreenAccessor;
import io.relaylink.protocol.BrandConfig;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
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
 * public/mapped IPv4) in parallel by TCP RTT with an early-finish grace window, and falls
 * back seamlessly to the free cloud relay (e4mc) with SRV-aware RTT probing.
 */
public final class Guest {
    private static final int DIRECT_PROBE_TIMEOUT_MS = 650;
    private static final long RACE_GRACE_MS = 120L;
    private static final int CLOUD_PROBE_TIMEOUT_MS = 1200;
    private static final AtomicInteger PROBE_THREAD_ID = new AtomicInteger();
    private static final ExecutorService PROBE_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "relaylink-route-probe-" + PROBE_THREAD_ID.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService RACE_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relaylink-race-timer");
        t.setDaemon(true);
        return t;
    });

    private record ProbeResult(DirectEndpoint endpoint, long rttMs, String label) {}

    private static volatile String activeKey = "";
    private static volatile String joinPassword = "";
    private static volatile boolean intentionalDisconnect;
    private static volatile boolean inRelayLinkSession;
    private static volatile boolean connecting;
    private static volatile String lastRouteLabel = "";
    private static volatile long lastRouteRttMs = -1L;
    private static final ReconnectPolicy RECONNECT = ReconnectPolicy.forGuestRecovery();

    private Guest() {}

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
        intentionalDisconnect = false;
        inRelayLinkSession = true;
        RECONNECT.reset();
        connectAsync(client, parent, code, code.secret(), preferDirect);
    }

    /** Manual rejoin triggered by the player: resets retry counter. */
    public static void rejoinLast(Minecraft client, Screen parent) {
        RECONNECT.reset();
        rejoinLastInternal(client, parent);
    }

    /** Automatic retry preserving exponential backoff attempt count. */
    private static void rejoinLastInternal(Minecraft client, Screen parent) {
        RelayLinkData.LastWorld last = RelayLinkData.lastWorld();
        if (last == null) {
            return;
        }
        Optional<InviteCode> parsed = InviteCode.decode(last.inviteEncoded());
        if (parsed.isEmpty()) {
            return;
        }
        intentionalDisconnect = false;
        inRelayLinkSession = true;
        connectAsync(client, parent, parsed.get(), last.rejoinKey(), true);
    }

    public static void markIntentionalDisconnect() {
        intentionalDisconnect = true;
        connecting = false;
        RECONNECT.cancel();
    }

    public static void onJoinedWorld() {
        connecting = false;
        RECONNECT.onConnected();
    }

    public static void onUnexpectedDisconnect() {
        connecting = false;
        if (!inRelayLinkSession || intentionalDisconnect || !RelayLinkData.permissions().autoReconnect()) {
            return;
        }
        if (RECONNECT.state() == ReconnectPolicy.State.CONNECTED || RECONNECT.state() == ReconnectPolicy.State.IDLE) {
            RECONNECT.onDisconnected(System.currentTimeMillis());
        }
    }

    public static boolean canOfferReconnect() {
        return inRelayLinkSession && !intentionalDisconnect && RelayLinkData.lastWorld() != null
                && RECONNECT.state() != ReconnectPolicy.State.CANCELLED;
    }

    public static void cancelAutoReconnect() {
        RECONNECT.cancel();
    }

    public static void onDisconnectedScreen() {
        connecting = false;
    }

    public static void triggerReconnectNow(Minecraft client, Screen parent) {
        long now = System.currentTimeMillis();
        RECONNECT.triggerImmediate(now);
        // Advance backoff schedule immediately so a quick failure waits instead of re-firing on the next tick.
        RECONNECT.onDisconnected(now);
        rejoinLastInternal(client, parent);
    }

    public static void tickAutoReconnect(Minecraft client) {
        if (connecting || !canOfferReconnect() || !(PlatformCompat.getScreen(client) instanceof DisconnectedScreen screen)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (RECONNECT.shouldAttemptNow(now) && RECONNECT.onDisconnected(now)) {
            rejoinLastInternal(client, screen);
        }
    }

    public static long reconnectCountdownSeconds() {
        return (RECONNECT.remainingDelayMs(System.currentTimeMillis()) + 999L) / 1000L;
    }

    public static int reconnectAttempt() {
        return RECONNECT.attempts();
    }

    private static void connectAsync(
            Minecraft client, Screen parent, InviteCode code, String key, boolean preferDirect) {
        activeKey = key;
        connecting = true;
        lastRouteLabel = "Probing...";
        lastRouteRttMs = -1L;

        if (!preferDirect && code.hasCloud()) {
            client.execute(() -> connectCloud(client, parent, code));
            return;
        }

        List<DirectEndpoint> candidates = filterCandidates(code);
        if (candidates.isEmpty()) {
            if (code.hasCloud()) {
                client.execute(() -> connectCloud(client, parent, code));
            } else if (code.hasDirect()) {
                DirectEndpoint only = code.directEndpoints().get(0);
                client.execute(() -> connectDirect(client, parent, only, -1L));
            } else {
                lastRouteLabel = "";
                connecting = false;
            }
            return;
        }

        if (candidates.size() == 1 && !code.hasCloud()) {
            DirectEndpoint only = candidates.get(0);
            client.execute(() -> connectDirect(client, parent, only, -1L));
            return;
        }

        // Parallel RTT race with early-finish grace window: once the first direct route replies,
        // wait at most 120ms for a faster sibling instead of stalling 650ms on a dead LAN IP.
        AtomicReference<@Nullable ProbeResult> bestRef = new AtomicReference<>();
        AtomicInteger remaining = new AtomicInteger(candidates.size());
        AtomicBoolean graceScheduled = new AtomicBoolean(false);
        CompletableFuture<@Nullable ProbeResult> winner = new CompletableFuture<>();

        for (DirectEndpoint ep : candidates) {
            PROBE_EXECUTOR.execute(() -> {
                ProbeResult res = probeEndpoint(ep, DIRECT_PROBE_TIMEOUT_MS);
                if (res != null) {
                    bestRef.updateAndGet(prev -> (prev == null || res.rttMs() < prev.rttMs()) ? res : prev);
                    if (graceScheduled.compareAndSet(false, true)) {
                        RACE_TIMER.schedule(() -> winner.complete(bestRef.get()), RACE_GRACE_MS, TimeUnit.MILLISECONDS);
                    }
                }
                if (remaining.decrementAndGet() == 0) {
                    winner.complete(bestRef.get());
                }
            });
        }

        winner.thenAccept(best -> client.execute(() -> {
            if (intentionalDisconnect) {
                connecting = false;
                return;
            }
            if (best != null) {
                connectDirect(client, parent, best.endpoint(), best.rttMs());
            } else if (code.hasCloud()) {
                connectCloud(client, parent, code);
            } else {
                connectDirect(client, parent, candidates.get(0), -1L);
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

    private static void connectDirect(Minecraft client, Screen parent, DirectEndpoint ep, long rttMs) {
        String addr = ep.formattedAddress();
        lastRouteLabel = classifyEndpoint(ep);
        lastRouteRttMs = rttMs;
        RelayLinkMod.LOGGER.info("Connecting via {} route to {} (rtt={}ms)",
                lastRouteLabel, addr, rttMs >= 0 ? rttMs : "?");
        ServerData data = new ServerData(BrandConfig.BRAND_NAME, addr, ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(addr), data, false, null);
    }

    private static void connectCloud(Minecraft client, Screen parent, InviteCode code) {
        String target = code.cloudDomain();
        lastRouteLabel = "CLOUD";
        lastRouteRttMs = -1L;
        RelayLinkMod.LOGGER.info("Connecting via CLOUD RELAY to {}", target);
        measureCloudRttAsync(target);
        ServerData data = new ServerData(BrandConfig.BRAND_NAME, target, ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(target), data, false, null);
    }

    private static void measureCloudRttAsync(String domain) {
        if (domain == null || domain.isBlank()) {
            return;
        }
        PROBE_EXECUTOR.execute(() -> {
            String host = domain.trim();
            int port = 25565;
            boolean explicitPort = false;
            int colon = host.lastIndexOf(':');
            if (colon > 0 && !host.endsWith("]")) {
                try {
                    port = Integer.parseInt(host.substring(colon + 1));
                    host = host.substring(0, colon);
                    explicitPort = true;
                } catch (NumberFormatException ignored) {}
            }
            if (!explicitPort) {
                String[] srv = resolveMinecraftSrv(host);
                if (srv != null) {
                    host = srv[0];
                    port = Integer.parseInt(srv[1]);
                }
            }
            long rtt = measureTcpRttMs(host, port, CLOUD_PROBE_TIMEOUT_MS);
            if (rtt >= 0 && "CLOUD".equals(lastRouteLabel)) {
                lastRouteRttMs = rtt;
            }
        });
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
        return new ProbeResult(ep, rtt, classifyEndpoint(ep));
    }

    private static long measureTcpRttMs(String host, int port, int timeoutMs) {
        long startNs = System.nanoTime();
        try (Socket s = new Socket()) {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), timeoutMs);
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
