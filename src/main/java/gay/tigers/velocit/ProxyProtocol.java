package gay.tigers.velocit;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

final class ProxyProtocol {
    private static final byte[] SIGNATURE = {13, 10, 13, 10, 0, 13, 10, 81, 85, 73, 84, 10};

    enum Mode { OFF, V1, V2, V2_PER_PACKET }

    static ByteBuf tcpHeader(ByteBufAllocator allocator, Mode mode, InetSocketAddress source,
                             InetSocketAddress destination) {
        if (mode != Mode.V1) {
            return v2Header(allocator, source, destination, false);
        }
        boolean ipv6 = source.getAddress().getAddress().length == 16;
        String family = ipv6 ? "TCP6" : "TCP4";
        String dst = sameFamily(source, destination) ? address(destination) : ipv6 ? "::" : "0.0.0.0";
        String header = "PROXY %s %s %s %d %d\r\n".formatted(
                family, address(source), dst, source.getPort(), destination.getPort());
        return Unpooled.copiedBuffer(header, StandardCharsets.US_ASCII);
    }

    static ByteBuf v2Header(ByteBufAllocator allocator, InetSocketAddress source, InetSocketAddress destination,
                            boolean datagram) {
        byte[] src = source.getAddress().getAddress();
        byte[] dst = sameFamily(source, destination) ? destination.getAddress().getAddress() : new byte[src.length];
        int addressLength = 2 * src.length + 4;
        int family = src.length == 4 ? 0x10 : 0x20;
        return allocator.buffer(16 + addressLength)
                .writeBytes(SIGNATURE).writeByte(0x21).writeByte(family | (datagram ? 2 : 1))
                .writeShort(addressLength).writeBytes(src).writeBytes(dst)
                .writeShort(source.getPort()).writeShort(destination.getPort());
    }

    private static boolean sameFamily(InetSocketAddress source, InetSocketAddress destination) {
        return source.getAddress().getAddress().length == destination.getAddress().getAddress().length;
    }

    private static String address(InetSocketAddress socket) {
        String literal = socket.getAddress().getHostAddress();
        int scope = literal.indexOf('%');
        return scope < 0 ? literal : literal.substring(0, scope);
    }
}
