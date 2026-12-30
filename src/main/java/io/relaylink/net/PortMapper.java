package io.relaylink.net;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automatic router port mapping helper supporting PCP, NAT-PMP, and UPnP IGD (SOAP)
 * for direct TCP (Minecraft Java) and UDP connections, with clean unmapping on session stop.
 */
public final class PortMapper {
    private static final int NAT_PMP_PCP_PORT = 5351;
    private static final int SSDP_PORT = 1900;
    private static final String SSDP_MULTICAST = "239.255.255.250";
    private static final int PROTO_TCP = 6;
    private static final int PROTO_UDP = 17;
    private static final int NAT_PMP_OP_MAP_UDP = 1;
    private static final int NAT_PMP_OP_MAP_TCP = 2;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final Pattern LOCATION_HEADER = Pattern.compile("(?im)^LOCATION:\\s*(\\S+)\\s*$");
    private static final Pattern WAN_IP_SERVICE = Pattern.compile(
            "(?is)<service>(.*?<serviceType>\\s*(urn:schemas-upnp-org:service:WAN(?:IP|PPP)Connection:\\d+)\\s*</serviceType>.*?)</service>");
    private static final Pattern CONTROL_URL = Pattern.compile("(?is)<controlURL>\\s*([^<]+?)\\s*</controlURL>");
    private static final Pattern NEW_EXTERNAL_IP = Pattern.compile("(?is)<NewExternalIPAddress>\\s*([^<]+?)\\s*</NewExternalIPAddress>");

    private PortMapper() {}

    public enum Protocol {
        PCP,
        NAT_PMP,
        UPNP_IGD
    }

    public enum Status {
        MAPPED,
        UNAVAILABLE,
        UNSUPPORTED,
        FAILED
    }

    public record MappingResult(
            Protocol protocol,
            Status status,
            DirectCandidate externalCandidate,
            String message,
            boolean tcp,
            String gatewayIp,
            int internalPort,
            String upnpControlUrl,
            String upnpServiceType,
            String localClientIp
    ) {
        public MappingResult(Protocol protocol, Status status, DirectCandidate externalCandidate, String message) {
            this(protocol, status, externalCandidate, message, false, null, 0, null, null, null);
        }

        public boolean isSuccess() {
            return status == Status.MAPPED && externalCandidate != null;
        }
    }

    /**
     * Attempts to create a direct TCP port mapping on the local router using PCP, NAT-PMP, or UPnP IGD.
     * Minecraft Java servers listen on TCP, so direct TCP mappings allow internet guests to skip relays.
     */
    public static MappingResult tryMapTcp(
            String localIpv4,
            int internalPort,
            int lifetimeSeconds,
            int timeoutMs) {
        int timeout = Math.max(250, Math.min(timeoutMs, 2500));
        if (internalPort <= 0 || internalPort > 65535) {
            return fail(Protocol.PCP, "Invalid TCP port: " + internalPort, true);
        }

        int gwTimeout = Math.min(timeout, 600);
        for (String gw : discoverGatewayCandidates(localIpv4)) {
            MappingResult pcp = tryPcpMap(gw, internalPort, lifetimeSeconds, gwTimeout, true);
            if (pcp.isSuccess()) {
                return pcp;
            }
            MappingResult pmp = tryNatPmpMap(gw, internalPort, lifetimeSeconds, gwTimeout, true);
            if (pmp.isSuccess()) {
                return pmp;
            }
        }
        return tryUpnpMapTcp(localIpv4, internalPort, lifetimeSeconds, timeout);
    }

    /** Removes a previously created PCP, NAT-PMP, or UPnP TCP/UDP mapping. Best-effort, never throws. */
    public static void unmap(MappingResult mapping) {
        if (mapping == null || !mapping.isSuccess()) {
            return;
        }
        try {
            switch (mapping.protocol()) {
                case PCP -> {
                    if (mapping.gatewayIp() != null && mapping.internalPort() > 0) {
                        tryPcpMap(mapping.gatewayIp(), mapping.internalPort(), 0, 800, mapping.tcp());
                    }
                }
                case NAT_PMP -> {
                    if (mapping.gatewayIp() != null && mapping.internalPort() > 0) {
                        tryNatPmpMap(mapping.gatewayIp(), mapping.internalPort(), 0, 800, mapping.tcp());
                    }
                }
                case UPNP_IGD -> {
                    if (mapping.upnpControlUrl() != null && mapping.upnpServiceType() != null && mapping.externalCandidate() != null) {
                        upnpDeletePortMapping(
                                mapping.upnpControlUrl(),
                                mapping.upnpServiceType(),
                                mapping.externalCandidate().port(),
                                mapping.tcp() ? "TCP" : "UDP");
                    }
                }
            }
        } catch (Throwable ignored) {
            // Best-effort router cleanup on shutdown.
        }
    }

    /** Returns likely IPv4 default gateway addresses without spawning external processes. */
    public static List<String> discoverGatewayCandidates(String localIpv4) {
        Set<String> gateways = new LinkedHashSet<>();
        // Fast zero-fork default gateway read on Linux.
        Path procRoute = Path.of("/proc/net/route");
        if (Files.isReadable(procRoute)) {
            try {
                for (String line : Files.readAllLines(procRoute, StandardCharsets.UTF_8)) {
                    String[] cols = line.trim().split("\\s+");
                    if (cols.length >= 3 && "00000000".equals(cols[1]) && !"00000000".equals(cols[2])) {
                        String gw = parseLittleEndianIpv4(cols[2]);
                        if (gw != null) {
                            gateways.add(gw);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        // Cross-platform heuristic for standard home routers (e.g., 192.168.1.1 / 192.168.0.1 / 10.0.0.1).
        if (localIpv4 != null && !localIpv4.isBlank()) {
            int lastDot = localIpv4.lastIndexOf('.');
            if (lastDot > 0 && !localIpv4.contains(":")) {
                String prefix = localIpv4.substring(0, lastDot + 1);
                gateways.add(prefix + "1");
                gateways.add(prefix + "254");
            }
        }
        return new ArrayList<>(gateways);
    }

    private static String parseLittleEndianIpv4(String hex) {
        if (hex == null || hex.length() != 8) {
            return null;
        }
        try {
            long val = Long.parseLong(hex, 16);
            int b0 = (int) (val & 0xFF);
            int b1 = (int) ((val >> 8) & 0xFF);
            int b2 = (int) ((val >> 16) & 0xFF);
            int b3 = (int) ((val >> 24) & 0xFF);
            return b0 + "." + b1 + "." + b2 + "." + b3;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static MappingResult tryMapUdp(
            String gatewayIp,
            int internalPort,
            int lifetimeSeconds,
            boolean enablePcp,
            boolean enableNatPmp,
            boolean enableUpnp,
            int timeoutMs) {
        int timeout = Math.max(250, Math.min(timeoutMs, 3000));
        if (internalPort <= 0 || internalPort > 65535) {
            return fail(Protocol.PCP, "Invalid UDP port: " + internalPort, false);
        }

        if (enablePcp && gatewayIp != null && !gatewayIp.isBlank()) {
            MappingResult pcp = tryPcpMap(gatewayIp, internalPort, lifetimeSeconds, timeout);
            if (pcp.isSuccess()) return pcp;
        }
        if (enableNatPmp && gatewayIp != null && !gatewayIp.isBlank()) {
            MappingResult pmp = tryNatPmpMap(gatewayIp, internalPort, lifetimeSeconds, timeout);
            if (pmp.isSuccess()) return pmp;
        }
        if (enableUpnp) {
            MappingResult upnp = probeUpnpIgd(timeout);
            if (upnp.isSuccess()) return upnp;
        }
        return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null,
                "No automatic UDP port mapping available (PCP/NAT-PMP/UPnP IGD did not respond)");
    }

    public static MappingResult tryNatPmpMap(String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs) {
        return tryNatPmpMap(gatewayIp, internalPort, lifetimeSeconds, timeoutMs, false);
    }

    public static MappingResult tryNatPmpMap(
            String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs, boolean tcp) {
        if (internalPort <= 0 || internalPort > 65535) {
            return fail(Protocol.NAT_PMP, "Invalid port: " + internalPort, tcp);
        }
        int op = tcp ? NAT_PMP_OP_MAP_TCP : NAT_PMP_OP_MAP_UDP;
        int respOp = 128 + op;
        int effectiveLifetime = Math.max(0, lifetimeSeconds);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress gw = InetAddress.getByName(gatewayIp);
            InetSocketAddress gwSock = new InetSocketAddress(gw, NAT_PMP_PCP_PORT);

            InetAddress externalAddr = null;
            if (effectiveLifetime > 0) {
                byte[] addrReq = new byte[]{0, 0};
                socket.send(new DatagramPacket(addrReq, addrReq.length, gwSock));
                byte[] addrBuf = new byte[16];
                DatagramPacket addrResp = new DatagramPacket(addrBuf, addrBuf.length);
                socket.receive(addrResp);
                if (addrResp.getLength() < 12 || (addrBuf[1] & 0xFF) != 128 || addrBuf[2] != 0 || addrBuf[3] != 0) {
                    return new MappingResult(Protocol.NAT_PMP, Status.UNSUPPORTED, null,
                            "NAT-PMP rejected external address query", tcp, gatewayIp, internalPort, null, null, null);
                }
                byte[] extIp = new byte[]{addrBuf[8], addrBuf[9], addrBuf[10], addrBuf[11]};
                externalAddr = Inet4Address.getByAddress(extIp);
            }

            ByteBuffer req = ByteBuffer.allocate(12);
            req.put((byte) 0).put((byte) op).putShort((short) 0);
            req.putShort((short) internalPort);
            req.putShort((short) internalPort);
            req.putInt(effectiveLifetime);
            socket.send(new DatagramPacket(req.array(), req.capacity(), gwSock));

            byte[] mapBuf = new byte[16];
            DatagramPacket mapResp = new DatagramPacket(mapBuf, mapBuf.length);
            socket.receive(mapResp);
            if (mapResp.getLength() < 16 || (mapBuf[1] & 0xFF) != respOp) {
                return fail(Protocol.NAT_PMP, "Invalid NAT-PMP mapping response", tcp);
            }
            ByteBuffer rb = ByteBuffer.wrap(mapBuf, 0, mapResp.getLength());
            rb.get();
            rb.get();
            int resultCode = rb.getShort() & 0xFFFF;
            if (resultCode != 0) {
                return fail(Protocol.NAT_PMP, "NAT-PMP error code " + resultCode, tcp);
            }
            if (effectiveLifetime == 0) {
                return new MappingResult(Protocol.NAT_PMP, Status.UNAVAILABLE, null,
                        "NAT-PMP mapping removed", tcp, gatewayIp, internalPort, null, null, null);
            }
            rb.getInt();
            rb.getShort();
            int mappedExternalPort = rb.getShort() & 0xFFFF;
            if (mappedExternalPort < 1 || mappedExternalPort > 65535) {
                return fail(Protocol.NAT_PMP, "NAT-PMP returned invalid port: " + mappedExternalPort, tcp);
            }
            if (externalAddr == null || !DirectCandidate.isPublicIpv4(externalAddr)) {
                return new MappingResult(Protocol.NAT_PMP, Status.UNAVAILABLE, null,
                        "NAT-PMP returned non-public external IP (likely CGNAT)", tcp, gatewayIp, internalPort, null, null, null);
            }
            DirectCandidate candidate = DirectCandidate.address(
                    DirectCandidate.CandidateType.IPV4_NAT_PMP, externalAddr, mappedExternalPort, null);
            return new MappingResult(Protocol.NAT_PMP, Status.MAPPED, candidate,
                    "NAT-PMP " + (tcp ? "TCP" : "UDP") + " mapping active",
                    tcp, gatewayIp, internalPort, null, null, null);
        } catch (SocketTimeoutException e) {
            return new MappingResult(Protocol.NAT_PMP, Status.UNAVAILABLE, null,
                    "NAT-PMP timed out", tcp, gatewayIp, internalPort, null, null, null);
        } catch (Throwable t) {
            return fail(Protocol.NAT_PMP, "NAT-PMP failed: " + t.getMessage(), tcp);
        }
    }

    public static MappingResult tryPcpMap(String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs) {
        return tryPcpMap(gatewayIp, internalPort, lifetimeSeconds, timeoutMs, false);
    }

    public static MappingResult tryPcpMap(
            String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs, boolean tcp) {
        if (internalPort <= 0 || internalPort > 65535) {
            return fail(Protocol.PCP, "Invalid port: " + internalPort, tcp);
        }
        int effectiveLifetime = Math.max(0, lifetimeSeconds);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress gw = InetAddress.getByName(gatewayIp);
            InetSocketAddress gwSock = new InetSocketAddress(gw, NAT_PMP_PCP_PORT);
            // Connect first so getLocalAddress() resolves the real interface IP instead of 0.0.0.0.
            socket.connect(gwSock);
            InetAddress local = socket.getLocalAddress();
            byte[] localIp16 = toIpv4MappedIpv6(local.getAddress());

            ByteBuffer req = ByteBuffer.allocate(60);
            req.put((byte) 2);
            req.put((byte) 1);
            req.putShort((short) 0);
            req.putInt(effectiveLifetime);
            req.put(localIp16);
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            req.put(nonce);
            req.put((byte) (tcp ? PROTO_TCP : PROTO_UDP));
            req.put(new byte[3]);
            req.putShort((short) internalPort);
            req.putShort((short) internalPort);
            req.put(new byte[16]);

            socket.send(new DatagramPacket(req.array(), req.capacity()));
            byte[] buf = new byte[64];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            socket.receive(resp);
            if (resp.getLength() < 60 || (buf[0] & 0xFF) != 2 || (buf[1] & 0xFF) != 129) {
                return fail(Protocol.PCP, "Invalid PCP response", tcp);
            }
            byte[] respNonce = Arrays.copyOfRange(buf, 24, 36);
            if (!Arrays.equals(nonce, respNonce)) {
                return fail(Protocol.PCP, "PCP nonce mismatch", tcp);
            }
            int resultCode = buf[3] & 0xFF;
            if (resultCode != 0) {
                return fail(Protocol.PCP, "PCP error code " + resultCode, tcp);
            }
            if (effectiveLifetime == 0) {
                return new MappingResult(Protocol.PCP, Status.UNAVAILABLE, null,
                        "PCP mapping removed", tcp, gatewayIp, internalPort, null, null, local.getHostAddress());
            }
            // RFC 6887 MAP response: bytes 40..41 internal port, 42..43 assigned external port, 44..59 external IP.
            ByteBuffer rb = ByteBuffer.wrap(buf, 40, 20);
            rb.getShort(); // internal port
            int extPort = rb.getShort() & 0xFFFF;
            if (extPort < 1 || extPort > 65535) {
                return fail(Protocol.PCP, "PCP returned invalid port: " + extPort, tcp);
            }
            byte[] extIp16 = new byte[16];
            rb.get(extIp16);
            InetAddress extAddr = fromIpv4MappedOrIpv6(extIp16);
            if (!DirectCandidate.isPublicIpv4(extAddr) && !DirectCandidate.isGlobalIpv6(extAddr)) {
                return new MappingResult(Protocol.PCP, Status.UNAVAILABLE, null,
                        "PCP returned non-public external IP (likely CGNAT)", tcp, gatewayIp, internalPort, null, null, local.getHostAddress());
            }
            DirectCandidate candidate = DirectCandidate.address(
                    DirectCandidate.CandidateType.IPV4_PCP, extAddr, extPort, null);
            return new MappingResult(Protocol.PCP, Status.MAPPED, candidate,
                    "PCP " + (tcp ? "TCP" : "UDP") + " mapping active",
                    tcp, gatewayIp, internalPort, null, null, local.getHostAddress());
        } catch (SocketTimeoutException e) {
            return new MappingResult(Protocol.PCP, Status.UNAVAILABLE, null,
                    "PCP timed out", tcp, gatewayIp, internalPort, null, null, null);
        } catch (Throwable t) {
            return fail(Protocol.PCP, "PCP failed: " + t.getMessage(), tcp);
        }
    }

    /** Discovers a UPnP IGD router and requests a TCP port mapping via SOAP. */
    public static MappingResult tryUpnpMapTcp(String localIpv4, int internalPort, int lifetimeSeconds, int timeoutMs) {
        if (localIpv4 == null || localIpv4.isBlank() || internalPort <= 0 || internalPort > 65535) {
            return fail(Protocol.UPNP_IGD, "Invalid UPnP arguments", true);
        }
        String location = discoverUpnpLocation(timeoutMs);
        if (location == null) {
            return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null,
                    "No UPnP IGD gateway responded", true, null, internalPort, null, null, localIpv4);
        }
        try {
            URI descUri = URI.create(location);
            if (!isSafeUpnpUri(descUri)) {
                return fail(Protocol.UPNP_IGD, "UPnP location is not a private LAN HTTP endpoint", true);
            }
            HttpRequest descReq = HttpRequest.newBuilder(descUri)
                    .timeout(Duration.ofMillis(Math.max(800, timeoutMs)))
                    .GET()
                    .build();
            HttpResponse<String> descResp = HTTP.send(descReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (descResp.statusCode() != 200 || descResp.body() == null) {
                return fail(Protocol.UPNP_IGD, "UPnP device description HTTP " + descResp.statusCode(), true);
            }
            Matcher sm = WAN_IP_SERVICE.matcher(descResp.body());
            if (!sm.find()) {
                return new MappingResult(Protocol.UPNP_IGD, Status.UNSUPPORTED, null,
                        "UPnP gateway has no WANIP/WANPPPConnection service", true, null, internalPort, null, null, localIpv4);
            }
            String serviceBlock = sm.group(1);
            String serviceType = sm.group(2);
            Matcher cm = CONTROL_URL.matcher(serviceBlock);
            if (!cm.find()) {
                return fail(Protocol.UPNP_IGD, "UPnP service missing controlURL", true);
            }
            URI controlUri = descUri.resolve(cm.group(1).trim());
            if (!isSafeUpnpUri(controlUri) || !sameResolvedHost(descUri.getHost(), controlUri.getHost())) {
                return fail(Protocol.UPNP_IGD, "UPnP control URL is not on the discovered router", true);
            }
            String controlUrl = controlUri.toString();

            String extIp = upnpGetExternalIp(controlUrl, serviceType, timeoutMs);
            if (extIp == null) {
                return fail(Protocol.UPNP_IGD, "UPnP GetExternalIPAddress failed", true);
            }
            InetAddress extAddr = InetAddress.getByName(extIp);
            if (!DirectCandidate.isPublicIpv4(extAddr)) {
                return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null,
                        "UPnP external IP " + extIp + " is private/CGNAT", true, null, internalPort, controlUrl, serviceType, localIpv4);
            }

            boolean ok = upnpAddPortMapping(controlUrl, serviceType, internalPort, localIpv4, "TCP",
                    Math.max(60, lifetimeSeconds), timeoutMs);
            if (!ok) {
                // Some routers only accept infinite lease duration (0).
                ok = upnpAddPortMapping(controlUrl, serviceType, internalPort, localIpv4, "TCP", 0, timeoutMs);
            }
            if (!ok) {
                return fail(Protocol.UPNP_IGD, "UPnP AddPortMapping rejected", true);
            }
            DirectCandidate candidate = DirectCandidate.address(
                    DirectCandidate.CandidateType.IPV4_UPNP, extAddr, internalPort, null);
            return new MappingResult(Protocol.UPNP_IGD, Status.MAPPED, candidate,
                    "UPnP IGD TCP mapping active", true, null, internalPort, controlUrl, serviceType, localIpv4);
        } catch (Throwable t) {
            return fail(Protocol.UPNP_IGD, "UPnP IGD mapping failed: " + t.getMessage(), true);
        }
    }

    public static MappingResult probeUpnpIgd(int timeoutMs) {
        String location = discoverUpnpLocation(timeoutMs);
        if (location != null) {
            return new MappingResult(Protocol.UPNP_IGD, Status.UNSUPPORTED, null,
                    "UPnP IGD gateway discovered at " + location);
        }
        return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null, "No UPnP IGD response");
    }

    private static String discoverUpnpLocation(int timeoutMs) {
        String search = "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + SSDP_MULTICAST + ":" + SSDP_PORT + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 1\r\n"
                + "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";
        long deadlineMs = System.currentTimeMillis() + Math.max(250, timeoutMs);
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] bytes = search.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(bytes, bytes.length,
                    new InetSocketAddress(InetAddress.getByName(SSDP_MULTICAST), SSDP_PORT)));
            byte[] buf = new byte[2048];
            // Loop through SSDP replies to skip non-router devices (smart TVs, Chromecasts, media servers).
            while (true) {
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                socket.setSoTimeout((int) remaining);
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                socket.receive(resp);
                String body = new String(buf, 0, resp.getLength(), StandardCharsets.UTF_8);
                String upper = body.toUpperCase(Locale.ROOT);
                if (!upper.contains("INTERNETGATEWAYDEVICE") && !upper.contains("WANIPCONNECTION")
                        && !upper.contains("WANPPPCONNECTION")) {
                    continue;
                }
                Matcher m = LOCATION_HEADER.matcher(body);
                if (m.find()) {
                    String location = m.group(1).trim();
                    try {
                        if (isSafeUpnpUri(URI.create(location), resp.getAddress())) {
                            return location;
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed or untrusted SSDP LOCATION values.
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String upnpGetExternalIp(String controlUrl, String serviceType, int timeoutMs) throws Exception {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:GetExternalIPAddress xmlns:u=\"" + serviceType + "\"/></s:Body></s:Envelope>";
        HttpResponse<String> resp = sendSoap(controlUrl, serviceType + "#GetExternalIPAddress", body, timeoutMs);
        if (resp.statusCode() != 200 || resp.body() == null) {
            return null;
        }
        Matcher m = NEW_EXTERNAL_IP.matcher(resp.body());
        return m.find() ? m.group(1).trim() : null;
    }

    private static boolean upnpAddPortMapping(
            String controlUrl, String serviceType, int port, String internalClient, String proto, int leaseSeconds, int timeoutMs)
            throws Exception {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:AddPortMapping xmlns:u=\"" + serviceType + "\">"
                + "<NewRemoteHost></NewRemoteHost>"
                + "<NewExternalPort>" + port + "</NewExternalPort>"
                + "<NewProtocol>" + proto + "</NewProtocol>"
                + "<NewInternalPort>" + port + "</NewInternalPort>"
                + "<NewInternalClient>" + escapeXml(internalClient) + "</NewInternalClient>"
                + "<NewEnabled>1</NewEnabled>"
                + "<NewPortMappingDescription>RelayLink Minecraft</NewPortMappingDescription>"
                + "<NewLeaseDuration>" + leaseSeconds + "</NewLeaseDuration>"
                + "</u:AddPortMapping></s:Body></s:Envelope>";
        HttpResponse<String> resp = sendSoap(controlUrl, serviceType + "#AddPortMapping", body, timeoutMs);
        return resp.statusCode() >= 200 && resp.statusCode() < 300;
    }

    private static void upnpDeletePortMapping(String controlUrl, String serviceType, int externalPort, String proto)
            throws Exception {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:DeletePortMapping xmlns:u=\"" + serviceType + "\">"
                + "<NewRemoteHost></NewRemoteHost>"
                + "<NewExternalPort>" + externalPort + "</NewExternalPort>"
                + "<NewProtocol>" + proto + "</NewProtocol>"
                + "</u:DeletePortMapping></s:Body></s:Envelope>";
        sendSoap(controlUrl, serviceType + "#DeletePortMapping", body, 1000);
    }

    private static HttpResponse<String> sendSoap(String controlUrl, String soapAction, String body, int timeoutMs)
            throws Exception {
        URI controlUri = URI.create(controlUrl);
        if (!isSafeUpnpUri(controlUri)) {
            throw new SecurityException("Refusing UPnP SOAP request to a non-local endpoint");
        }
        HttpRequest req = HttpRequest.newBuilder(controlUri)
                .timeout(Duration.ofMillis(Math.max(800, timeoutMs)))
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPAction", "\"" + soapAction + "\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * Only trust UPnP endpoints that resolve exclusively to private/link-local LAN addresses.
     * SSDP is unauthenticated on the local network, so accepting arbitrary LOCATION/control
     * URLs would let a rogue device make this client issue HTTP requests to public services.
     */
    static boolean isSafeUpnpUri(URI uri) {
        return isSafeUpnpUri(uri, null);
    }

    private static boolean isSafeUpnpUri(URI uri, InetAddress expectedAddress) {
        if (uri == null || !"http".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null || uri.getFragment() != null) {
            return false;
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            if (addresses.length == 0) {
                return false;
            }
            boolean expectedMatched = expectedAddress == null;
            for (InetAddress address : addresses) {
                if (expectedAddress != null && expectedAddress.equals(address)) {
                    expectedMatched = true;
                }
                boolean local = address.isSiteLocalAddress() || address.isLinkLocalAddress();
                if (address instanceof Inet6Address v6) {
                    byte[] bytes = v6.getAddress();
                    local |= bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc; // IPv6 ULA fc00::/7
                }
                if (!local || address.isLoopbackAddress() || address.isMulticastAddress() || address.isAnyLocalAddress()) {
                    return false;
                }
            }
            return expectedMatched;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean sameResolvedHost(String firstHost, String secondHost) {
        if (firstHost == null || secondHost == null) {
            return false;
        }
        try {
            List<InetAddress> first = Arrays.asList(InetAddress.getAllByName(firstHost));
            for (InetAddress address : InetAddress.getAllByName(secondHost)) {
                if (first.contains(address)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static MappingResult fail(Protocol protocol, String msg, boolean tcp) {
        return new MappingResult(protocol, Status.FAILED, null, msg, tcp, null, 0, null, null, null);
    }

    private static byte[] toIpv4MappedIpv6(byte[] addr) {
        if (addr != null && addr.length == 16) return addr;
        byte[] out = new byte[16];
        out[10] = (byte) 0xFF;
        out[11] = (byte) 0xFF;
        if (addr != null && addr.length == 4) {
            System.arraycopy(addr, 0, out, 12, 4);
        }
        return out;
    }

    private static InetAddress fromIpv4MappedOrIpv6(byte[] addr16) throws Exception {
        boolean v4Mapped = true;
        for (int i = 0; i < 10; i++) {
            if (addr16[i] != 0) {
                v4Mapped = false;
                break;
            }
        }
        if (v4Mapped && (addr16[10] & 0xFF) == 0xFF && (addr16[11] & 0xFF) == 0xFF) {
            byte[] v4 = new byte[4];
            System.arraycopy(addr16, 12, v4, 0, 4);
            return Inet4Address.getByAddress(v4);
        }
        return InetAddress.getByAddress(addr16);
    }
}
