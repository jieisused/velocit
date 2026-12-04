package gay.tigers.velocit;

import gg.playit.api.ApiClient.RunData;
import gg.playit.api.ApiClient.Tunnel;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

record TunnelRoutes(Map<Long, TunnelRoutes.Route> byId, Set<Integer> tcpPorts, boolean hasUdp) {
    static final TunnelRoutes EMPTY = new TunnelRoutes(Map.of(), Set.of(), false);
    static final String JAVA_NAME = "Velocit Java";
    static final String JAVA_TYPE = "minecraft-java";

    static TunnelRoutes from(RunData data, InetSocketAddress listener, boolean forwardIp) {
        Map<Long, Route> routes = new HashMap<>();
        Set<Integer> ports = new HashSet<>();
        boolean udpPresent = false;
        for (Tunnel tunnel : data.tunnels() == null ? List.<Tunnel>of() : data.tunnels()) {
            boolean tcp = "tcp".equals(tunnel.port_type()) || "both".equals(tunnel.port_type());
            boolean udp = "udp".equals(tunnel.port_type()) || "both".equals(tunnel.port_type());
            if ((!tcp && !udp) || tunnel.port_count() < 1 || unsupported(tunnel.tunnel_type())) {
                continue;
            }
            String host = tunnel.field("local_ip");
            if (host == null || host.isBlank() || host.equals("0.0.0.0")) {
                host = "127.0.0.1";
            } else if (host.equals("::") || host.equals("0:0:0:0:0:0:0:0")) {
                host = "::1";
            }
            String portSetting = tunnel.field("local_port");
            int port = parsePort(portSetting);
            boolean javaTunnel = tcp && JAVA_TYPE.equals(tunnel.tunnel_type());
            boolean onListenerHost = matchesListenerHost(host, listener);
            boolean usesListener = javaTunnel && (JAVA_NAME.equals(tunnel.name())
                    || (onListenerHost && port == listener.getPort())
                    || (portSetting == null && data.selfManaged()));
            ProxyProtocol.Mode mode = switch (String.valueOf(tunnel.field("proxy_protocol"))) {
                case "proxy-protocol-v1" -> ProxyProtocol.Mode.V1;
                case "proxy-protocol-v2" -> ProxyProtocol.Mode.V2;
                case "proxy-protocol-v2-pkt" -> ProxyProtocol.Mode.V2_PER_PACKET;
                default -> ProxyProtocol.Mode.OFF;
            };
            if (usesListener) {
                host = listener.getHostString();
                port = listener.getPort();
                mode = forwardIp ? ProxyProtocol.Mode.V1 : ProxyProtocol.Mode.OFF;
            }
            if (port == 0 || port + tunnel.port_count() - 1 > 65_535) {
                continue;
            }
            if (tcp && (usesListener || onListenerHost)) {
                for (int offset = 0; offset < tunnel.port_count(); offset++) {
                    ports.add(port + offset);
                }
            }
            if (tunnel.disabled_reason() != null || tunnel.internal_id() == 0) {
                continue;
            }
            routes.put(tunnel.internal_id(), new Route(host, port, tunnel.port_count(), tcp, udp, mode,
                    usesListener, tunnel.display_address()));
            udpPresent |= udp;
        }
        return new TunnelRoutes(Map.copyOf(routes), Set.copyOf(ports), udpPresent);
    }

    private static boolean matchesListenerHost(String host, InetSocketAddress listener) {
        var address = listener.getAddress();
        return host.equalsIgnoreCase(listener.getHostString())
                || (address != null && (host.equalsIgnoreCase(address.getHostAddress())
                    || (address.isLoopbackAddress() && (host.equalsIgnoreCase("localhost")
                        || (host.equals("::1") && address.getAddress().length == 16)))));
    }

    private static boolean unsupported(String type) {
        return "https".equals(type) || "nethernet".equals(type) || "nethernet-with-signaling".equals(type);
    }

    private static int parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            return port >= 1 && port <= 65_535 ? port : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    record Route(String host, int basePort, int portCount, boolean tcp, boolean udp, ProxyProtocol.Mode proxy,
                 boolean velocity, String displayAddress) {
        InetSocketAddress target(int offset) {
            return offset >= 0 && offset < portCount ? InetSocketAddress.createUnresolved(host, basePort + offset) : null;
        }
    }
}
