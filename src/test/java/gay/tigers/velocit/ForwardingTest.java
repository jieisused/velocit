package gay.tigers.velocit;

import gay.tigers.velocit.configuration.Config;
import gg.playit.api.ApiClient;
import gg.playit.messages.UdpFlow;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ForwardingTest {
    private static final String LOCAL = "127.0.0.1";

    @Test
    void routesUseTunnelIdAndPortOffset() {
        var data = new ApiClient.RunData("agent", List.of(
                tunnel(10, "Old Minecraft", "minecraft-java", "tcp", 1, null, "0.0.0.0", "25570"),
                tunnel(20, "Geyser", "minecraft-bedrock", "udp", 2, null, "127.0.0.1", "19132"),
                tunnel(30, "Votes", null, "tcp", 1, null, "192.0.2.10", "8192"),
                tunnel(40, "Disabled", null, "tcp", 1, "disabled", "127.0.0.1", "8193"),
                tunnel(50, "Website", "https", "tcp", 1, null, "127.0.0.1", "8080"),
                tunnel(60, "Separate Java server", "minecraft-java", "tcp", 1, null, "192.0.2.11", "25570")
        ), List.of(), new ApiClient.Permissions(false));

        var routes = TunnelRoutes.from(data, new InetSocketAddress(LOCAL, 25570), true);
        assertEquals(ProxyProtocol.Mode.V1, routes.byId().get(10L).proxy());
        assertEquals(25570, routes.byId().get(10L).target(0).getPort());
        assertTrue(routes.hasUdp());
        assertFalse(routes.byId().get(20L).tcp());
        assertEquals(19133, routes.byId().get(20L).target(1).getPort());
        assertNull(routes.byId().get(20L).target(2));
        assertEquals("192.0.2.10", routes.byId().get(30L).target(0).getHostString());
        assertFalse(routes.tcpPorts().contains(8192));
        assertNull(routes.byId().get(40L));
        assertTrue(routes.tcpPorts().contains(8193));
        assertNull(routes.byId().get(50L));
        assertEquals("192.0.2.11", routes.byId().get(60L).target(0).getHostString());
        assertEquals(ProxyProtocol.Mode.OFF, routes.byId().get(60L).proxy());
    }

    @Test
    void existingTomlKeepsCredentialsAndSettings(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("config.toml"), """
                PlayitSecret = "example-key"
                TCPPorts = [25571, 8192]
                EnableIpForwarding = false
                """);
        var config = new Config(directory);
        config.save();
        var reloaded = new Config(directory);
        assertEquals("example-key", reloaded.settings.PlayitSecret);
        assertArrayEquals(new int[]{25571, 8192}, reloaded.settings.TCPPorts);
        assertFalse(reloaded.settings.EnableIpForwarding);
    }

    @Test
    void tcpForwardsPayloadAfterClaimAndProxyHeader() throws Exception {
        var loops = new NioEventLoopGroup(1);
        try (var claim = new ServerSocket(); var origin = new ServerSocket()) {
            claim.bind(new InetSocketAddress(LOCAL, 0));
            origin.bind(new InetSocketAddress(LOCAL, 0));
            claim.setSoTimeout(3_000);
            origin.setSoTimeout(3_000);
            var closed = new CountDownLatch(1);
            var target = InetSocketAddress.createUnresolved(LOCAL, origin.getLocalPort());
            new VelocitTcpTunnel(loops.next(), target, new InetSocketAddress("2001:db8::2", 44444),
                    new InetSocketAddress("203.0.113.7", 25571), ProxyProtocol.Mode.V1, closed::countDown)
                    .start((InetSocketAddress) claim.getLocalSocketAddress(), new byte[]{1, 2, 3});

            try (var remote = claim.accept()) {
                remote.setSoTimeout(3_000);
                assertArrayEquals(new byte[]{1, 2, 3}, remote.getInputStream().readNBytes(3));
                remote.getOutputStream().write(new byte[3]);
                remote.getOutputStream().flush();
                remote.getOutputStream().write(new byte[]{0, 0, 0, 0, 0, 4, 5, 6});
                try (var local = origin.accept()) {
                    local.setSoTimeout(3_000);
                    byte[] header = "PROXY TCP6 2001:db8:0:0:0:0:0:2 :: 44444 25571\r\n".getBytes(StandardCharsets.US_ASCII);
                    assertArrayEquals(header, local.getInputStream().readNBytes(header.length));
                    assertArrayEquals(new byte[]{4, 5, 6}, local.getInputStream().readNBytes(3));
                    local.getOutputStream().write(new byte[]{7, 8});
                    assertArrayEquals(new byte[]{7, 8}, remote.getInputStream().readNBytes(2));
                }
            }
            assertTrue(closed.await(3, TimeUnit.SECONDS));
        } finally {
            loops.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void udpRelaysGameDatagramsWithCorrectReplyFooter() throws Exception {
        var loops = new NioEventLoopGroup(1);
        try (var relay = new DatagramSocket(new InetSocketAddress(LOCAL, 0));
             var origin = new DatagramSocket(new InetSocketAddress(LOCAL, 0));
             var tunnel = new VelocitUdpTunnel(loops.next(), id -> id == 55
                     ? new TunnelRoutes.Route(LOCAL, origin.getLocalPort() - 1, 2, false, true,
                        ProxyProtocol.Mode.OFF, false, null)
                     : null)) {
            relay.setSoTimeout(3_000);
            origin.setSoTimeout(3_000);
            tunnel.configure((InetSocketAddress) relay.getLocalSocketAddress(), new byte[]{3, 4, 5});
            var establish = receive(relay);
            assertEquals(3, establish.getLength());
            relay.send(new DatagramPacket(ByteBuffer.allocate(8).putLong(0xd01fe6830ddce781L).array(),
                    8, establish.getSocketAddress()));

            byte[] payload = new byte[4096];
            new Random(42).nextBytes(payload);
            var peer = new InetSocketAddress("198.51.100.10", 40000);
            var endpoint = new InetSocketAddress("203.0.113.7", 19133);
            byte[] footer = new UdpFlow(endpoint, peer, 13, 55, 1, false).replyFooter();
            byte[] outbound = ByteBuffer.allocate(payload.length + footer.length).put(payload).put(footer).array();
            relay.send(new DatagramPacket(outbound, outbound.length, establish.getSocketAddress()));

            var toOrigin = receive(origin);
            assertArrayEquals(payload, copy(toOrigin));
            origin.send(new DatagramPacket(payload, payload.length, toOrigin.getSocketAddress()));
            var response = receive(relay);
            var flow = UdpFlow.read(ByteBuffer.wrap(copy(response)));
            assertNotNull(flow);
            assertEquals(endpoint, flow.peer());
            assertEquals(peer, flow.endpoint());
            assertEquals(13, flow.serverId());
            assertEquals(55, flow.tunnelId());
            assertEquals(1, flow.portOffset());
            assertArrayEquals(payload, java.util.Arrays.copyOf(copy(response), payload.length));
        } finally {
            loops.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }

    private static ApiClient.Tunnel tunnel(long id, String name, String type, String proto, int count, String disabled,
                                           String host, String port) {
        var config = new ApiClient.TunnelConfig(List.of(new ApiClient.ConfigField("local_ip", host),
                new ApiClient.ConfigField("local_port", port)));
        return new ApiClient.Tunnel(id, name, null, proto, count, type, config, disabled);
    }

    private static DatagramPacket receive(DatagramSocket socket) throws Exception {
        var packet = new DatagramPacket(new byte[8192], 8192);
        socket.receive(packet);
        return packet;
    }

    private static byte[] copy(DatagramPacket packet) {
        return java.util.Arrays.copyOf(packet.getData(), packet.getLength());
    }
}
