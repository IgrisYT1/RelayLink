package io.relaylink.protocol;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-contained invitation code carrying a secret and one or more connection routes:
 * <ul>
 *   <li>Built-in free cloud relay: {@code e:<host>} (uses compact shorthand without {@code .e4mc.link})</li>
 *   <li>Direct / LAN / IPv6 / mapped TCP endpoints: {@code d:<host>:<port>} (one or more, separated by {@code ~})</li>
 * </ul>
 * Guests race all direct endpoints in parallel by RTT before falling back to the cloud relay.
 * <p>Example multi-route code:
 * {@code RL-<secret>@e:brave-wolf.sg~d:192.168.1.5:54321~d:[2405:201::1]:54321~d:203.0.113.9:54321}.
 */
public record InviteCode(
        String secret,
        String cloudDomain,
        List<DirectEndpoint> directEndpoints
) {
    /** Maximum direct routes packed into one invite code to keep codes chat-friendly. */
    public static final int MAX_DIRECT_ENDPOINTS = 4;

    private static final String CLOUD_SUFFIX = ".e4mc.link";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern EXTRACT = Pattern.compile(
            Pattern.quote(BrandConfig.INVITE_PREFIX) + "([A-Za-z0-9_-]{16,32})@([^\\s,;\"'<>]+)");
    private static final Pattern CLOUD_PART = Pattern.compile(
            "^e:([A-Za-z0-9.-]{1,253}(?::\\d{1,5})?)$");
    private static final Pattern DIRECT_PART = Pattern.compile(
            "^d:(\\[[0-9a-fA-F:]+]|[A-Za-z0-9.-]{1,253}):(\\d{1,5})$");

    /** A direct TCP endpoint (LAN IPv4, global IPv6, public IPv4, or router-mapped external IPv4). */
    public record DirectEndpoint(String host, int port) {
        public DirectEndpoint {
            Objects.requireNonNull(host, "host");
            String trimmed = host.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("Direct endpoint host must not be blank");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid direct port: " + port);
            }
            // Strip surrounding brackets and zone id before normalizing IPv6 into bracketed form.
            if (trimmed.startsWith("[")) {
                trimmed = trimmed.substring(1);
            }
            if (trimmed.endsWith("]")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            int pct = trimmed.indexOf('%');
            if (pct >= 0) {
                trimmed = trimmed.substring(0, pct);
            }
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("Direct endpoint host must not be blank");
            }
            if (trimmed.contains(":")) {
                trimmed = "[" + trimmed + "]";
            }
            host = trimmed;
        }

        public boolean isIpv6() {
            return host.startsWith("[") && host.endsWith("]");
        }

        public String rawHost() {
            return isIpv6() ? host.substring(1, host.length() - 1) : host;
        }

        public String formattedAddress() {
            return host + ":" + port;
        }
    }

    public InviteCode {
        Objects.requireNonNull(secret, "secret");
        cloudDomain = cloudDomain == null ? "" : cloudDomain.trim();
        if (directEndpoints == null || directEndpoints.isEmpty()) {
            directEndpoints = List.of();
        } else {
            List<DirectEndpoint> deduped = new ArrayList<>(Math.min(MAX_DIRECT_ENDPOINTS, directEndpoints.size()));
            Set<String> seen = new LinkedHashSet<>();
            for (DirectEndpoint ep : directEndpoints) {
                if (ep == null) {
                    continue;
                }
                String key = ep.rawHost().toLowerCase(Locale.ROOT) + ":" + ep.port();
                if (seen.add(key)) {
                    deduped.add(ep);
                    if (deduped.size() >= MAX_DIRECT_ENDPOINTS) {
                        break;
                    }
                }
            }
            directEndpoints = List.copyOf(deduped);
        }
    }

    public static String newSecret() {
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static InviteCode cloudOnly(String secret, String cloudDomain) {
        return new InviteCode(secret, cloudDomain, List.of());
    }

    public static InviteCode directOnly(String secret, String directHost, int directPort) {
        return new InviteCode(secret, "", singleList(directHost, directPort));
    }

    public static InviteCode cloudHybrid(String secret, String cloudDomain, String directHost, int directPort) {
        return new InviteCode(secret, cloudDomain, singleList(directHost, directPort));
    }

    public static InviteCode withRoutes(String secret, String cloudDomain, List<DirectEndpoint> endpoints) {
        return new InviteCode(secret, cloudDomain, endpoints);
    }

    private static List<DirectEndpoint> singleList(String host, int port) {
        if (host == null || host.isBlank() || port <= 0) {
            return List.of();
        }
        return List.of(new DirectEndpoint(host, port));
    }

    public boolean hasCloud() {
        return !cloudDomain.isEmpty();
    }

    public boolean hasDirect() {
        return !directEndpoints.isEmpty();
    }

    /** Primary (first) direct host for backwards compatibility. */
    public String directHost() {
        return directEndpoints.isEmpty() ? "" : directEndpoints.get(0).host();
    }

    /** Primary (first) direct port for backwards compatibility. */
    public int directPort() {
        return directEndpoints.isEmpty() ? 0 : directEndpoints.get(0).port();
    }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append(BrandConfig.INVITE_PREFIX).append(secret).append('@');
        boolean wrote = false;
        if (hasCloud()) {
            String compact = cloudDomain.endsWith(CLOUD_SUFFIX)
                    ? cloudDomain.substring(0, cloudDomain.length() - CLOUD_SUFFIX.length())
                    : cloudDomain;
            sb.append("e:").append(compact);
            wrote = true;
        }
        for (DirectEndpoint ep : directEndpoints) {
            if (wrote) {
                sb.append('~');
            }
            sb.append("d:").append(ep.formattedAddress());
            wrote = true;
        }
        return sb.toString();
    }

    /** Formats a human-friendly shareable invite message for Discord/WhatsApp. */
    public String formatShareMessage(String worldName, String hostName, String roleLabel) {
        String mode = (hasCloud() && hasDirect()) ? "Cloud + Direct (" + directEndpoints.size() + " routes)"
                : hasCloud() ? "Cloud Relay"
                : "Direct";
        return "Join " + hostName + "'s " + BrandConfig.BRAND_NAME + " world \"" + worldName
                + "\" [" + mode + ", Role: " + roleLabel + "]! Open " + BrandConfig.BRAND_NAME
                + " > Join > Paste: " + encode();
    }

    /** Finds and parses the first valid RelayLink invite code anywhere inside {@code text}. */
    public static Optional<InviteCode> decode(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher m = EXTRACT.matcher(text);
        while (m.find()) {
            String secret = m.group(1);
            String body = m.group(2);
            while (body.endsWith(".") || body.endsWith(")") || body.endsWith("]") || body.endsWith("!")) {
                body = body.substring(0, body.length() - 1);
            }
            Optional<InviteCode> parsed = parseBody(secret, body);
            if (parsed.isPresent()) {
                return parsed;
            }
        }
        return Optional.empty();
    }

    private static Optional<InviteCode> parseBody(String secret, String body) {
        String[] parts = body.split("~");
        if (parts.length == 0 || parts.length > MAX_DIRECT_ENDPOINTS + 2) {
            return Optional.empty();
        }
        String cloudDomain = "";
        List<DirectEndpoint> endpoints = new ArrayList<>();
        boolean matchedAny = false;

        for (String part : parts) {
            Matcher cm = CLOUD_PART.matcher(part);
            if (cm.matches()) {
                if (!cloudDomain.isEmpty()) {
                    return Optional.empty();
                }
                String raw = cm.group(1);
                if (!raw.contains(":") && !raw.endsWith(CLOUD_SUFFIX) && raw.chars().filter(c -> c == '.').count() <= 1) {
                    cloudDomain = raw + CLOUD_SUFFIX;
                } else {
                    cloudDomain = raw;
                }
                matchedAny = true;
                continue;
            }
            Matcher dm = DIRECT_PART.matcher(part);
            if (dm.matches()) {
                int port = parsePort(dm.group(2));
                if (port <= 0) {
                    return Optional.empty();
                }
                if (endpoints.size() < MAX_DIRECT_ENDPOINTS) {
                    endpoints.add(new DirectEndpoint(dm.group(1), port));
                }
                matchedAny = true;
                continue;
            }
            return Optional.empty();
        }

        if (!matchedAny) {
            return Optional.empty();
        }
        return Optional.of(new InviteCode(secret, cloudDomain, endpoints));
    }

    private static int parsePort(String raw) {
        try {
            int port = Integer.parseInt(raw);
            return (port >= 1 && port <= 65535) ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public String stripBrackets(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host == null ? "" : host;
    }
}
