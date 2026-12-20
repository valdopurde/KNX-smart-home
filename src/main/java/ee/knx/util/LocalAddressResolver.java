package ee.knx.util;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Resolves the server's own IPv4 address for display on the Info view without spawning
 * subprocesses or performing DNS lookups.
 */
public final class LocalAddressResolver {

    private static final String[] VIRTUAL_OR_TUNNEL_PREFIXES = {
            "docker", "br-", "veth", "virbr", "podman", "cni", "flannel", "kube",
            "utun", "tun", "tap", "tailscale", "wg", "zt", "awdl", "llw", "bridge",
            "vboxnet", "vmnet"
    };

    record InterfaceAddressCandidate(
            String interfaceName,
            boolean pointToPoint,
            boolean virtual,
            Inet4Address address
    ) {}

    private LocalAddressResolver() {}

    /**
     * Resolves the server's own IP address.
     *
     * <p>When {@code bindAddress} is a specific non-wildcard address (for example {@code 192.168.0.50}
     * or {@code 127.0.0.1}), that address is returned directly. When bound to a wildcard address
     * ({@code 0.0.0.0} or {@code ::}), probes the local routing table toward {@code preferredPeerHost}
     * (without transmitting any packets) and falls back to scanning active non-loopback IPv4 interfaces.
     */
    public static String resolve(String bindAddress, String preferredPeerHost, int preferredPeerPort) {
        String explicit = normalizeExplicitBindAddress(bindAddress);
        if (explicit != null) {
            return explicit;
        }

        byte[] preferredPeerIpv4 = parseIpv4Literal(preferredPeerHost);
        if (preferredPeerIpv4 != null) {
            String probed = probeRouteAddress(preferredPeerIpv4, preferredPeerPort);
            if (probed != null) {
                return probed;
            }
        }

        String fromInterfaces = selectBestAddress(collectInterfaceCandidates(), preferredPeerIpv4);
        if (fromInterfaces != null) {
            return fromInterfaces;
        }

        try {
            InetAddress localHost = InetAddress.getLocalHost();
            if (isUsableIpv4(localHost)) {
                return localHost.getHostAddress();
            }
        } catch (Exception ignored) {
            // Fall through to null.
        }
        return null;
    }

    static String normalizeExplicitBindAddress(String bindAddress) {
        if (bindAddress == null) {
            return null;
        }
        String trimmed = bindAddress.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (isWildcardBind(trimmed)) {
            return null;
        }
        if ("localhost".equalsIgnoreCase(trimmed)) {
            return "127.0.0.1";
        }
        return trimmed;
    }

    static boolean isWildcardBind(String addr) {
        return "0.0.0.0".equals(addr)
                || "::".equals(addr)
                || "0:0:0:0:0:0:0:0".equals(addr)
                || "*".equals(addr);
    }

    static String selectBestAddress(List<InterfaceAddressCandidate> candidates, byte[] preferredPeerIpv4) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        String bestAddress = null;
        int bestScore = Integer.MIN_VALUE;
        for (InterfaceAddressCandidate candidate : candidates) {
            if (candidate == null || !isUsableIpv4(candidate.address())) {
                continue;
            }
            int score = scoreCandidate(candidate, preferredPeerIpv4);
            if (score > bestScore) {
                bestScore = score;
                bestAddress = candidate.address().getHostAddress();
            }
        }
        return bestAddress;
    }

    static byte[] parseIpv4Literal(String host) {
        if (host == null) {
            return null;
        }
        String trimmed = host.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    private static String probeRouteAddress(byte[] peerIpv4, int peerPort) {
        try {
            InetAddress peer = InetAddress.getByAddress(peerIpv4);
            if (!isUsableIpv4(peer)) {
                return null;
            }
            int effectivePort = (peerPort >= 1 && peerPort <= 65_535) ? peerPort : 3671;
            try (DatagramSocket probe = new DatagramSocket()) {
                probe.connect(peer, effectivePort);
                InetAddress local = probe.getLocalAddress();
                if (isUsableIpv4(local)) {
                    return local.getHostAddress();
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Fall back to interface enumeration when UDP route probing is unavailable.
        }
        return null;
    }

    private static List<InterfaceAddressCandidate> collectInterfaceCandidates() {
        List<InterfaceAddressCandidate> candidates = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return candidates;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                try {
                    if (!iface.isUp() || iface.isLoopback()) {
                        continue;
                    }
                    String name = iface.getName();
                    boolean pointToPoint = iface.isPointToPoint();
                    boolean virtual = iface.isVirtual();
                    Enumeration<InetAddress> addresses = iface.getInetAddresses();
                    while (addresses.hasMoreElements()) {
                        InetAddress addr = addresses.nextElement();
                        if (addr instanceof Inet4Address ipv4 && isUsableIpv4(ipv4)) {
                            candidates.add(new InterfaceAddressCandidate(name, pointToPoint, virtual, ipv4));
                        }
                    }
                } catch (SocketException ignored) {
                    // Skip interfaces that disappear or fail inspection.
                }
            }
        } catch (SocketException ignored) {
            // Return whatever candidates were collected.
        }
        return candidates;
    }

    private static int scoreCandidate(InterfaceAddressCandidate candidate, byte[] preferredPeerIpv4) {
        boolean physical = !candidate.pointToPoint()
                && !candidate.virtual()
                && !isVirtualOrTunnelName(candidate.interfaceName());
        boolean siteLocal = candidate.address().isSiteLocalAddress();
        boolean sameSubnet24 = preferredPeerIpv4 != null
                && sharesPrefix24(candidate.address().getAddress(), preferredPeerIpv4);

        if (physical && sameSubnet24) return 5;
        if (physical && siteLocal) return 4;
        if (physical) return 3;
        if (sameSubnet24) return 2;
        if (siteLocal) return 1;
        return 0;
    }

    private static boolean sharesPrefix24(byte[] a, byte[] b) {
        return a != null && b != null && a.length == 4 && b.length == 4
                && a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }

    private static boolean isVirtualOrTunnelName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        for (String prefix : VIRTUAL_OR_TUNNEL_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUsableIpv4(InetAddress addr) {
        return addr instanceof Inet4Address
                && !addr.isAnyLocalAddress()
                && !addr.isLoopbackAddress()
                && !addr.isLinkLocalAddress()
                && !addr.isMulticastAddress();
    }
}
