package io.relaylink.net;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import org.junit.jupiter.api.Test;

class PortMapperTest {
    @Test
    void acceptsPrivateLanRouterHttpEndpoints() {
        assertTrue(PortMapper.isSafeUpnpUri(URI.create("http://192.168.1.1:5000/rootDesc.xml")));
        assertTrue(PortMapper.isSafeUpnpUri(URI.create("http://10.0.0.1:1900/igd.xml")));
        assertTrue(PortMapper.isSafeUpnpUri(URI.create("http://[fd00::1]:5000/igd.xml")));
    }

    @Test
    void rejectsPublicAndNonHttpUpnpEndpoints() {
        assertFalse(PortMapper.isSafeUpnpUri(URI.create("http://203.0.113.10:5000/rootDesc.xml")));
        assertFalse(PortMapper.isSafeUpnpUri(URI.create("https://192.168.1.1/rootDesc.xml")));
        assertFalse(PortMapper.isSafeUpnpUri(URI.create("ftp://192.168.1.1/rootDesc.xml")));
        assertFalse(PortMapper.isSafeUpnpUri(URI.create("http://user@192.168.1.1/rootDesc.xml")));
        assertFalse(PortMapper.isSafeUpnpUri(URI.create("http://127.0.0.1/rootDesc.xml")));
    }
}
