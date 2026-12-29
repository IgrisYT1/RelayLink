package io.relaylink;

import io.netty.channel.ChannelFuture;
import io.netty.channel.local.LocalServerChannel;
import io.relaylink.compat.CloudRelayBridge;
import io.relaylink.config.RelayLinkData;
import io.relaylink.mixin.ConnectionListenerAccessor;
import io.relaylink.mixin.IntegratedServerAccessor;
import io.relaylink.net.DirectCandidate;
import io.relaylink.net.PortMapper;
import io.relaylink.protocol.HostGate;
import io.relaylink.protocol.HostPermissions;
import io.relaylink.protocol.InviteCode;
import io.relaylink.protocol.InviteCode.DirectEndpoint;
import io.relaylink.protocol.InviteManager;
import io.relaylink.protocol.InviteRecord;
import io.relaylink.protocol.Permission;
import io.relaylink.protocol.auth.PasswordAuthGate;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.HttpUtil;
import org.jspecify.annotations.Nullable;

/**
 * Active hosted world session supporting up to 100 players with lowest-ping routing:
 * <ul>
 *   <li>Direct LAN IPv4 (same Wi-Fi / hotspot)</li>
 *   <li>Direct global IPv6 (peer-to-peer over IPv6 ISPs with zero relay hop)</li>
 *   <li>Direct public IPv4 or automatic router TCP port mapping (PCP / NAT-PMP / UPnP IGD)</li>
 *   <li>Built-in free cloud relay fallback (e4mc MIT, zero setup)</li>
 * </ul>
 */
public final class HostSession {
    public enum LinkStatus { CONNECTING, CLOUD_ONLINE, DIRECT_ONLY, OFFLINE }

    private static final long LOCAL_IP_CACHE_MS = 30_000L;
    private static final int PORT_MAP_LIFETIME_SEC = 3600;
    private static final int PORT_MAP_RENEW_TICKS = 45 * 60 * 20;

    private static final ExecutorService NET_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "relaylink-net-probe");
        t.setDaemon(true);
        return t;
    });

    private static volatile @Nullable HostSession current;
    private static volatile String cachedLocalAddress = "127.0.0.1";
    private static volatile @Nullable String cachedGlobalIpv6;
    private static volatile @Nullable String cachedPublicIpv4;
    private static volatile boolean cachedCgnatDetected;
    private static volatile long cachedLocalAddressAtMs;

    public final HostGate gate;
    public final InviteManager invites;
    public final HostPermissions permissions;

    private final IntegratedServer server;
    private int publishedPort;
    private int sessionTicks;
    private volatile @Nullable PasswordAuthGate passwordGate;
    private volatile PortMapper.@Nullable MappingResult activePortMapping;
    private volatile String directRouteSummary = "Scanning...";

    private HostSession(IntegratedServer server) {
        this.server = server;
        this.permissions = RelayLinkData.permissions();
        this.invites = new InviteManager();
        this.gate = new HostGate(
                server.getSingleplayerProfile().name(),
                permissions,
                invites,
                RelayLinkData::isTrustedFriend,
                RelayLinkData::isBlockedFriend,
                RelayLinkData::isKnownFriend);
        refreshPasswordGate();
    }

    private void startNetworking(int port) {
        this.publishedPort = port;
        this.sessionTicks = 0;
        refreshLocalAddress();
        updateDirectRouteSummary();
        applyPlayerCap(permissions.maxPlayers());
        applyViewDistance(RelayLinkData.viewDistance());
        applySimulationDistance(RelayLinkData.simulationDistance());
        applyDefaultGameMode(RelayLinkData.defaultGameMode());
        applyAutoSave(RelayLinkData.isAutoSaveEnabled());
        if (shouldUseCloudRelay()) {
            CloudRelayBridge.activate();
        }
        if (permissions.allowDirectConnections() && cachedPublicIpv4 == null) {
            scheduleTcpPortMap(port);
        }
    }

    private void scheduleTcpPortMap(int port) {
        String localIp = cachedLocalAddress;
        NET_EXECUTOR.execute(() -> {
            if (current != this || !permissions.allowDirectConnections()) {
                return;
            }
            if ("127.0.0.1".equals(localIp)) {
                return;
            }
            PortMapper.MappingResult result = PortMapper.tryMapTcp(localIp, port, PORT_MAP_LIFETIME_SEC, 1500);
            if (current != this) {
                if (result.isSuccess()) {
                    PortMapper.unmap(result);
                }
                return;
            }
            if (result.isSuccess()) {
                this.activePortMapping = result;
                RelayLinkMod.LOGGER.info("RelayLink direct TCP mapping active: {} ({})",
                        result.externalCandidate().formatCompact(), result.protocol());
            } else {
                RelayLinkMod.LOGGER.debug("RelayLink TCP auto-mapping unavailable: {}", result.message());
            }
            updateDirectRouteSummary();
        });
    }

    private void updateDirectRouteSummary() {
        List<String> tags = new ArrayList<>(3);
        if (!"127.0.0.1".equals(cachedLocalAddress)) {
            tags.add("LAN");
        }
        if (cachedGlobalIpv6 != null) {
            tags.add("IPv6");
        }
        PortMapper.MappingResult mapping = activePortMapping;
        if (cachedPublicIpv4 != null) {
            tags.add("Public IPv4");
        } else if (mapping != null && mapping.isSuccess()) {
            tags.add(mapping.protocol().name().replace("_IGD", "").replace('_', '-') + " TCP");
        }
        if (tags.isEmpty()) {
            directRouteSummary = cachedCgnatDetected ? "Cloud Only (CGNAT)" : "Relay / Loopback";
        } else {
            String base = String.join(" + ", tags);
            if (cachedGlobalIpv6 == null && cachedPublicIpv4 == null && (mapping == null || !mapping.isSuccess()) && cachedCgnatDetected) {
                base += " (CGNAT)";
            }
            directRouteSummary = base;
        }
    }

    public static @Nullable HostSession current() {
        return current;
    }

    public static boolean start(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || server.isPublished()) {
            return false;
        }
        int port = HttpUtil.getAvailablePort();
        HostPermissions perms = RelayLinkData.permissions();
        HostSession session = new HostSession(server);
        // Set before publishServer so E4mcSessionMixin allows cloud relay startup only for RelayLink worlds.
        current = session;
        server.setUsesAuthentication(RelayLinkData.isOnlineMode());
        boolean allowCommands = perms.grantOpToCoHosts();
        if (!io.relaylink.compat.PlatformCompat.publishServer(server, allowCommands, port)) {
            server.setUsesAuthentication(true);
            session.destroyPasswordGate();
            current = null;
            CloudRelayBridge.stop();
            return false;
        }
        session.startNetworking(port);
        RelayLinkMod.LOGGER.info(
                "RelayLink hosting \"{}\" on port {} (cap={}, mode={}, password={}, direct={}, cloudAvailable={})",
                session.worldName(), port, perms.maxPlayers(), perms.connectionMode().displayName(),
                session.passwordGate != null, session.directRouteSummary, CloudRelayBridge.isAvailable());
        return true;
    }

    public static void stopHosting() {
        HostSession session = current;
        if (session == null) {
            return;
        }
        IntegratedServer server = session.server;
        List<ChannelFuture> channels =
                ((ConnectionListenerAccessor) server.getConnection()).relaylink$channels();
        synchronized (channels) {
            channels.removeIf(opened -> {
                if (opened.channel() instanceof LocalServerChannel) {
                    return false;
                }
                // Non-blocking close prevents stalling the Minecraft client/UI thread.
                opened.channel().close();
                return true;
            });
        }
        CloudRelayBridge.stop();
        IntegratedServerAccessor access = (IntegratedServerAccessor) server;
        if (access.relaylink$lanPinger() != null) {
            access.relaylink$lanPinger().interrupt();
            access.relaylink$setLanPinger(null);
        }
        access.relaylink$setPublishedPort(-1);
        stop();
        server.setUsesAuthentication(true);
        server.execute(() -> {
            Component reason = Component.translatable("relaylink.refused.world_closed");
            for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
                if (!server.isSingleplayerOwner(player.nameAndId())) {
                    player.connection.disconnect(reason);
                }
            }
        });
    }

    public static void stop() {
        HostSession session = current;
        current = null;
        if (session != null) {
            CloudRelayBridge.stop();
            PortMapper.MappingResult mapping = session.activePortMapping;
            session.activePortMapping = null;
            if (mapping != null) {
                java.util.concurrent.CompletableFuture.runAsync(() -> PortMapper.unmap(mapping), NET_EXECUTOR)
                        .orTimeout(450, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .exceptionally(ignored -> null);
            }
            session.destroyPasswordGate();
            session.gate.close();
            RelayLinkData.savePermissions();
        }
    }

    public @Nullable PasswordAuthGate passwordGate() {
        return passwordGate;
    }

    public void refreshPasswordGate() {
        PasswordAuthGate old = this.passwordGate;
        this.passwordGate = RelayLinkData.createPasswordGate();
        if (old != null) {
            old.destroy();
        }
    }

    private void destroyPasswordGate() {
        PasswordAuthGate old = this.passwordGate;
        this.passwordGate = null;
        if (old != null) {
            old.destroy();
        }
    }

    public boolean shouldUseCloudRelay() {
        return CloudRelayBridge.isAvailable()
                && permissions.connectionMode() != HostPermissions.ConnectionMode.DIRECT_ONLY;
    }

    public String worldName() {
        return server.getWorldData().getLevelName();
    }

    public String hostName() {
        return server.getSingleplayerProfile().name();
    }

    public int publishedPort() {
        return publishedPort;
    }

    public int onlinePlayerCount() {
        return server.getPlayerList().getPlayerCount();
    }

    public int maxPlayers() {
        return permissions.maxPlayers();
    }

    public String directRouteSummary() {
        return directRouteSummary;
    }

    public boolean hasGlobalIpv6() {
        return cachedGlobalIpv6 != null;
    }

    public boolean hasMappedOrPublicIpv4() {
        PortMapper.MappingResult mapping = activePortMapping;
        return cachedPublicIpv4 != null || (mapping != null && mapping.isSuccess());
    }

    /** Dynamically adjusts the live integrated server cap (2–100 players). */
    public void applyPlayerCap(int cap) {
        permissions.setMaxPlayers(cap);
        RelayLinkData.savePermissionsAsync();
    }

    public void applyViewDistance(int distance) {
        RelayLinkData.setViewDistance(distance);
        int d = RelayLinkData.viewDistance();
        server.execute(() -> server.getPlayerList().setViewDistance(d));
    }

    public void applySimulationDistance(int distance) {
        RelayLinkData.setSimulationDistance(distance);
        int d = RelayLinkData.simulationDistance();
        server.execute(() -> server.getPlayerList().setSimulationDistance(d));
    }

    public void applyDefaultGameMode(String modeName) {
        RelayLinkData.setDefaultGameMode(modeName);
        net.minecraft.world.level.GameType type = switch (RelayLinkData.defaultGameMode()) {
            case "CREATIVE" -> net.minecraft.world.level.GameType.CREATIVE;
            case "ADVENTURE" -> net.minecraft.world.level.GameType.ADVENTURE;
            case "SPECTATOR" -> net.minecraft.world.level.GameType.SPECTATOR;
            default -> net.minecraft.world.level.GameType.SURVIVAL;
        };
        server.execute(() -> server.setDefaultGameType(type));
    }

    public void applyAutoSave(boolean enabled) {
        RelayLinkData.setAutoSaveEnabled(enabled);
        server.execute(() -> server.setAutoSave(enabled));
    }

    public void applyOnlineMode(boolean enabled) {
        RelayLinkData.setOnlineMode(enabled);
        server.execute(() -> server.setUsesAuthentication(enabled));
    }

    public double serverMspt() {
        return server.getAverageTickTimeNanos() / 1_000_000.0;
    }

    public double serverTps() {
        double mspt = serverMspt();
        return mspt <= 0.0 ? 20.0 : Math.min(20.0, 1000.0 / Math.max(mspt, 50.0));
    }

    /** Returns a connected player's live ping in ms, or -1 if not found. */
    public int playerLatency(String name) {
        if (name == null) {
            return -1;
        }
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (player == null || player.connection == null) {
            return -1;
        }
        return player.connection.latency();
    }

    public String serverVersion() {
        return server.getServerVersion();
    }

    public LinkStatus linkStatus() {
        if (!shouldUseCloudRelay()) {
            return LinkStatus.DIRECT_ONLY;
        }
        return switch (CloudRelayBridge.status()) {
            case ONLINE -> LinkStatus.CLOUD_ONLINE;
            case CONNECTING, OFF -> LinkStatus.CONNECTING;
            case OFFLINE -> LinkStatus.OFFLINE;
        };
    }

    public @Nullable String cloudDomain() {
        return CloudRelayBridge.address();
    }

    public void tick() {
        CloudRelayBridge.tick(shouldUseCloudRelay());
        sessionTicks++;
        if (sessionTicks % PORT_MAP_RENEW_TICKS == 0 && permissions.allowDirectConnections() && cachedPublicIpv4 == null) {
            scheduleTcpPortMap(publishedPort);
        }
    }

    /**
     * Builds a multi-route invite code containing all available direct paths (LAN IPv4,
     * global IPv6, public/mapped IPv4) plus the built-in free cloud relay fallback.
     */
    public InviteCode buildInviteCode(InviteRecord record) {
        HostPermissions.ConnectionMode mode = permissions.connectionMode();
        String cloud = shouldUseCloudRelay() ? CloudRelayBridge.address() : null;
        boolean includeDirect = mode != HostPermissions.ConnectionMode.CLOUD_ONLY
                && permissions.allowDirectConnections();

        List<DirectEndpoint> endpoints = new ArrayList<>(InviteCode.MAX_DIRECT_ENDPOINTS);
        if (includeDirect && publishedPort > 0) {
            String lan = localAddress();
            if (!"127.0.0.1".equals(lan)) {
                endpoints.add(new DirectEndpoint(lan, publishedPort));
            }
            String v6 = cachedGlobalIpv6;
            if (v6 != null && !v6.isBlank()) {
                endpoints.add(new DirectEndpoint(v6, publishedPort));
            }
            String pubV4 = cachedPublicIpv4;
            if (pubV4 != null && !pubV4.isBlank()) {
                endpoints.add(new DirectEndpoint(pubV4, publishedPort));
            } else {
                PortMapper.MappingResult mapping = activePortMapping;
                if (mapping != null && mapping.isSuccess()) {
                    DirectCandidate ext = mapping.externalCandidate();
                    endpoints.add(new DirectEndpoint(ext.host(), ext.port()));
                }
            }
        }

        if (cloud != null && !cloud.isEmpty()) {
            return InviteCode.withRoutes(record.secret, cloud, endpoints);
        }
        if (endpoints.isEmpty() && publishedPort > 0) {
            endpoints.add(new DirectEndpoint(localAddress(), publishedPort));
        }
        return InviteCode.withRoutes(record.secret, "", endpoints);
    }

    public String primaryInviteEncoded() {
        return buildInviteCode(gate.primaryInvite()).encode();
    }

    public void kick(String name, String reason) {
        if (name == null || isOwner(name)) {
            return;
        }
        gate.forget(name);
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayerByName(name);
            if (player != null && !server.isSingleplayerOwner(player.nameAndId())) {
                player.connection.disconnect(reason == null || reason.isBlank()
                        ? Component.translatable("relaylink.refused.kicked")
                        : Component.literal(reason));
            }
        });
    }

    public void ban(String name, String reason) {
        if (name == null || isOwner(name)) {
            return;
        }
        String finalReason = reason == null || reason.isBlank() ? "Banned by host" : reason;
        permissions.ban(name, finalReason, 0L);
        RelayLinkData.savePermissionsAsync();
        kick(name, "You were banned from this world: " + finalReason);
    }

    public void unban(String name) {
        permissions.unban(name);
        RelayLinkData.savePermissionsAsync();
    }

    public void setPlayerRole(String name, Permission.Role role) {
        if (name == null || isOwner(name)) {
            return;
        }
        permissions.setRole(name, role);
        RelayLinkData.savePermissionsAsync();
    }

    public boolean isOwner(String name) {
        return name != null && server.getSingleplayerProfile().name().equalsIgnoreCase(name);
    }

    public static String localAddress() {
        long now = System.currentTimeMillis();
        if (now - cachedLocalAddressAtMs > LOCAL_IP_CACHE_MS) {
            refreshLocalAddress();
        }
        return cachedLocalAddress;
    }

    /** Refreshes cached LAN IPv4, global IPv6, public IPv4, and CGNAT flags in one scan. */
    public static void refreshLocalAddress() {
        cachedLocalAddressAtMs = System.currentTimeMillis();
        String lan = null;
        String globalV6 = null;
        String pubV4 = null;
        boolean sawCgnat = false;

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(new InetSocketAddress("8.8.8.8", 53));
            if (socket.getLocalAddress() instanceof Inet4Address address && !address.isAnyLocalAddress()) {
                if (DirectCandidate.isPublicIpv4(address)) {
                    pubV4 = address.getHostAddress();
                    lan = pubV4;
                } else {
                    lan = address.getHostAddress();
                    if (DirectCandidate.isCgnatIpv4(address.getAddress())) {
                        sawCgnat = true;
                    }
                }
            }
        } catch (SocketException | UncheckedIOException ignored) {}

        try {
            for (NetworkInterface card : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!card.isUp() || card.isLoopback() || card.isVirtual()) {
                    continue;
                }
                for (InetAddress address : Collections.list(card.getInetAddresses())) {
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isMulticastAddress()) {
                        continue;
                    }
                    if (globalV6 == null && DirectCandidate.isGlobalIpv6(address) && !isTransitionIpv6(address)) {
                        globalV6 = DirectCandidate.normalizeHostAddress(address);
                    } else if (DirectCandidate.isPublicIpv4(address)) {
                        if (pubV4 == null) {
                            pubV4 = address.getHostAddress();
                        }
                    } else if (address instanceof Inet4Address v4 && DirectCandidate.isCgnatIpv4(v4.getAddress())) {
                        sawCgnat = true;
                    } else if (lan == null && address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        lan = address.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) {}

        cachedLocalAddress = lan != null ? lan : "127.0.0.1";
        cachedGlobalIpv6 = globalV6;
        cachedPublicIpv4 = pubV4;
        cachedCgnatDetected = sawCgnat;
        HostSession active = current;
        if (active != null) {
            active.updateDirectRouteSummary();
        }
    }

    /** Skips legacy Teredo (2001:0000::/32) and 6to4 (2002::/16) tunnels which add relay latency. */
    private static boolean isTransitionIpv6(InetAddress addr) {
        byte[] b = addr.getAddress();
        if (b.length != 16) {
            return true;
        }
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        int third = b[2] & 0xFF;
        int fourth = b[3] & 0xFF;
        boolean isTeredo = first == 0x20 && second == 0x01 && third == 0x00 && fourth == 0x00;
        boolean is6to4 = first == 0x20 && second == 0x02;
        return isTeredo || is6to4;
    }
}
