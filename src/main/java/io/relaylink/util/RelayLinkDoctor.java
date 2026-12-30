package io.relaylink.util;

import io.relaylink.Guest;
import io.relaylink.HostSession;
import io.relaylink.compat.CloudRelayBridge;
import io.relaylink.config.RelayLinkData;
import io.relaylink.net.DirectCandidate;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Self-diagnostics for RelayLink: reports hosting state, cloud relay status, password protection,
 * and IPv4/CGNAT/IPv6 network interfaces without blocking the game thread.
 */
public final class RelayLinkDoctor {
    private RelayLinkDoctor() {}

    public static CompletableFuture<String> runReportAsync() {
        return CompletableFuture.supplyAsync(RelayLinkDoctor::runReport);
    }

    public static String runReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== RelayLink Diagnostics ===\n");
        HostSession session = HostSession.current();
        sb.append("Hosting active: ").append(session != null).append('\n');
        if (session != null) {
            sb.append("Players: ").append(session.onlinePlayerCount()).append('/').append(session.maxPlayers()).append('\n');
            sb.append(String.format(Locale.ROOT, "Performance: %.1f TPS (%.1f mspt)\n",
                    session.serverTps(), session.serverMspt()));
            sb.append("Link status: ").append(session.linkStatus()).append('\n');
            sb.append("Direct routes: ").append(session.directRouteSummary()).append('\n');
        }
        String guestRoute = Guest.lastRouteSummary();
        if (!guestRoute.isEmpty()) {
            sb.append("Last guest route: ").append(guestRoute).append('\n');
        }
        sb.append("Host controls: PvP=").append(RelayLinkData.isPvpEnabled() ? "ON" : "OFF")
                .append(", Online=").append(RelayLinkData.isOnlineMode() ? "ON" : "OFF")
                .append(", View/Sim=").append(RelayLinkData.viewDistance()).append('/').append(RelayLinkData.simulationDistance())
                .append(", Compress=").append(RelayLinkData.compressionThreshold() < 0 ? "OFF" : RelayLinkData.compressionThreshold() + "B")
                .append(", KeepAlive60s=").append(RelayLinkData.isHotspotKeepAlive() ? "ON" : "OFF")
                .append('\n');
        sb.append("Password protection: ").append(RelayLinkData.isPasswordActive() ? "ON" : "OFF").append('\n');
        sb.append("Cloud relay available: ").append(CloudRelayBridge.isAvailable())
                .append(" (status=").append(CloudRelayBridge.status());
        if (CloudRelayBridge.status() == CloudRelayBridge.Status.OFFLINE && CloudRelayBridge.retryAttempt() > 0) {
            sb.append(", retry #").append(CloudRelayBridge.retryAttempt())
                    .append(" in ").append(CloudRelayBridge.retryCountdownSeconds()).append('s');
        }
        sb.append(")\n");
        String addr = CloudRelayBridge.address();
        if (addr != null) {
            sb.append("Cloud relay address: ").append(addr).append('\n');
        }
        sb.append("Active optimizations: ").append(MixinHealth.summary()).append('\n');
        sb.append("Caches: UUID=").append(UuidFixer.cacheSize())
                .append(", Skins=").append(SkinFixer.cacheSize())
                .append(" (overrides=").append(SkinFixer.overrideCount()).append(")\n");

        List<String> globalIpv6 = new ArrayList<>();
        List<String> siteIpv4 = new ArrayList<>();
        List<String> cgnatIpv4 = new ArrayList<>();
        List<String> publicIpv4 = new ArrayList<>();

        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress netAddr = addrs.nextElement();
                    if (netAddr.isLoopbackAddress() || netAddr.isLinkLocalAddress() || netAddr.isMulticastAddress()) {
                        continue;
                    }
                    String entry = iface.getName() + ": " + DirectCandidate.normalizeHostAddress(netAddr);
                    if (DirectCandidate.isGlobalIpv6(netAddr)) {
                        globalIpv6.add(entry);
                    } else if (DirectCandidate.isPublicIpv4(netAddr)) {
                        publicIpv4.add(entry);
                    } else if (DirectCandidate.isCgnatIpv4(netAddr.getAddress())) {
                        cgnatIpv4.add(entry);
                    } else if (netAddr.isSiteLocalAddress()) {
                        siteIpv4.add(entry);
                    }
                }
            }
        } catch (Exception e) {
            sb.append("Interface scan failed: ").append(e.getMessage()).append('\n');
        }

        sb.append("Public IPv4: ").append(publicIpv4.isEmpty() ? "none" : String.join(", ", publicIpv4)).append('\n');
        sb.append("LAN/Private IPv4: ").append(siteIpv4.isEmpty() ? "none" : String.join(", ", siteIpv4)).append('\n');
        sb.append("CGNAT IPv4: ").append(cgnatIpv4.isEmpty() ? "none" : String.join(", ", cgnatIpv4)).append('\n');
        sb.append("Global IPv6: ").append(globalIpv6.isEmpty() ? "none" : String.join(", ", globalIpv6)).append('\n');
        if (!cgnatIpv4.isEmpty() && publicIpv4.isEmpty()) {
            if (!globalIpv6.isEmpty()) {
                sb.append("Tip: CGNAT on IPv4, but global IPv6 is active — RelayLink will use direct IPv6 when guests support IPv6.\n");
            } else {
                sb.append("Tip: CGNAT detected with no global IPv6 — internet guests use Cloud Relay. For lowest ping, let a player with global IPv6 host.\n");
            }
        }
        return sb.toString();
    }
}
