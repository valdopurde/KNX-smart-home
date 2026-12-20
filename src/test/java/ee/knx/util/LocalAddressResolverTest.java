package ee.knx.util;

import org.junit.jupiter.api.Test;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalAddressResolverTest {

    @Test
    void returnsExplicitNonWildcardBindAddressDirectly() {
        assertEquals("192.168.0.50", LocalAddressResolver.resolve("192.168.0.50", "192.168.0.18", 3671));
        assertEquals("127.0.0.1", LocalAddressResolver.resolve("127.0.0.1", "192.168.0.18", 3671));
        assertEquals("127.0.0.1", LocalAddressResolver.resolve("localhost", "192.168.0.18", 3671));
        assertEquals("::1", LocalAddressResolver.resolve("[::1]", "192.168.0.18", 3671));
    }

    @Test
    void detectsWildcardBindAddresses() {
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress(null));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("   "));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("0.0.0.0"));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("::"));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("[::]"));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("0:0:0:0:0:0:0:0"));
        assertNull(LocalAddressResolver.normalizeExplicitBindAddress("*"));
    }

    @Test
    void prefersPhysicalLanInterfaceMatchingPeerSubnetOverOtherNicsAndTunnels() throws Exception {
        byte[] knxPeer = LocalAddressResolver.parseIpv4Literal("192.168.0.18");
        List<LocalAddressResolver.InterfaceAddressCandidate> candidates = List.of(
                candidate("docker0", false, false, "172.17.0.1"),
                candidate("utun0", true, false, "10.8.0.2"),
                candidate("wlan0", false, false, "192.168.1.44"),
                candidate("eth0", false, false, "192.168.0.105")
        );

        assertEquals("192.168.0.105", LocalAddressResolver.selectBestAddress(candidates, knxPeer));
    }

    @Test
    void prefersPhysicalSiteLocalOverPublicAndVirtualInterfaces() throws Exception {
        byte[] knxPeer = LocalAddressResolver.parseIpv4Literal("192.168.0.18");
        List<LocalAddressResolver.InterfaceAddressCandidate> candidates = List.of(
                candidate("docker0", false, false, "192.168.0.99"),
                candidate("eth1", false, false, "203.0.113.10"),
                candidate("en0", false, false, "10.0.1.25")
        );

        assertEquals("10.0.1.25", LocalAddressResolver.selectBestAddress(candidates, knxPeer));
    }

    @Test
    void fallsBackToVirtualOrTunnelWhenOnlyVirtualInterfacesExist() throws Exception {
        List<LocalAddressResolver.InterfaceAddressCandidate> candidates = List.of(
                candidate("tailscale0", true, false, "100.64.0.12"),
                candidate("docker0", false, false, "172.17.0.1")
        );

        assertEquals("172.17.0.1", LocalAddressResolver.selectBestAddress(candidates, null));
    }

    @Test
    void ignoresLoopbackLinkLocalAndWildcardCandidates() throws Exception {
        List<LocalAddressResolver.InterfaceAddressCandidate> candidates = List.of(
                candidate("lo", false, false, "127.0.0.1"),
                candidate("eth0", false, false, "127.0.1.1"),
                candidate("eth0", false, false, "169.254.12.34"),
                candidate("eth0", false, false, "0.0.0.0")
        );

        assertNull(LocalAddressResolver.selectBestAddress(candidates, LocalAddressResolver.parseIpv4Literal("192.168.0.18")));
        assertNull(LocalAddressResolver.selectBestAddress(List.of(), null));
    }

    @Test
    void parsesValidIpv4LiteralsAndRejectsHostnamesOrMalformedInput() {
        byte[] parsed = LocalAddressResolver.parseIpv4Literal("192.168.0.18");
        assertTrue(parsed != null && parsed.length == 4);
        assertEquals((byte) 192, parsed[0]);
        assertEquals((byte) 168, parsed[1]);
        assertEquals((byte) 0, parsed[2]);
        assertEquals((byte) 18, parsed[3]);

        assertNull(LocalAddressResolver.parseIpv4Literal("baos.local"));
        assertNull(LocalAddressResolver.parseIpv4Literal("192.168.0.256"));
        assertNull(LocalAddressResolver.parseIpv4Literal("192.168.0"));
        assertNull(LocalAddressResolver.parseIpv4Literal(""));
        assertFalse(LocalAddressResolver.isWildcardBind("192.168.0.105"));
    }

    private static LocalAddressResolver.InterfaceAddressCandidate candidate(
            String ifaceName,
            boolean pointToPoint,
            boolean virtual,
            String ip
    ) throws Exception {
        byte[] bytes = LocalAddressResolver.parseIpv4Literal(ip);
        Inet4Address addr = (Inet4Address) InetAddress.getByAddress(bytes);
        return new LocalAddressResolver.InterfaceAddressCandidate(ifaceName, pointToPoint, virtual, addr);
    }
}
