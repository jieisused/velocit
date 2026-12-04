package gg.playit.messages;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;

public record UdpFlow(InetSocketAddress peer, InetSocketAddress endpoint, long serverId, long tunnelId,
                      int portOffset, boolean ipv6) {
    private static final long IPV4_FOOTER = 0x5cb867cf78817399L;
    private static final long IPV6_FOOTER = 0x6cb667cf78817369L;
    private static final long ESTABLISHED = 0xd01fe6830ddce781L;

    public static boolean isEstablished(ByteBuffer packet) {
        return packet.remaining() >= Long.BYTES && packet.getLong(packet.limit() - Long.BYTES) == ESTABLISHED;
    }

    public static UdpFlow read(ByteBuffer packet) {
        if (packet.remaining() < 40) {
            return null;
        }
        long kind = packet.getLong(packet.limit() - Long.BYTES);
        boolean ipv6 = kind == IPV6_FOOTER;
        if (ipv6 ? packet.remaining() < 62 : kind != IPV4_FOOTER || packet.getShort(packet.limit() - 10) != 0) {
            return null;
        }

        ByteBuffer in = packet.duplicate().position(packet.limit() - (ipv6 ? 62 : 40));
        byte[] peer = new byte[ipv6 ? 16 : 4];
        byte[] endpoint = new byte[peer.length];
        in.get(peer).get(endpoint);
        try {
            var source = new InetSocketAddress(InetAddress.getByAddress(peer), Short.toUnsignedInt(in.getShort()));
            var destination = new InetSocketAddress(InetAddress.getByAddress(endpoint), Short.toUnsignedInt(in.getShort()));
            return new UdpFlow(source, destination, in.getLong(), in.getLong(), Short.toUnsignedInt(in.getShort()), ipv6);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Invalid UDP address length", e);
        }
    }

    public int footerLength() {
        return ipv6 ? 62 : 40;
    }

    public byte[] replyFooter() {
        // The v6 footer stores 16 bytes per IP even when Java represents a mapped address as IPv4.
        var out = ByteBuffer.allocate(footerLength());
        writeAddress(out, endpoint.getAddress());
        writeAddress(out, peer.getAddress());
        out.putShort((short) endpoint.getPort()).putShort((short) peer.getPort());
        out.putLong(serverId).putLong(tunnelId).putShort((short) portOffset);
        if (!ipv6) {
            out.putShort((short) 0);
        }
        return out.putLong(ipv6 ? IPV6_FOOTER : IPV4_FOOTER).array();
    }

    private void writeAddress(ByteBuffer out, InetAddress address) {
        byte[] bytes = address.getAddress();
        if (ipv6 && bytes.length == 4) {
            out.putLong(0).putInt(0xffff);
        }
        out.put(bytes);
    }
}
