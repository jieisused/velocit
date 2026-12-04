package gay.tigers.velocit;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.ReadTimeoutHandler;

import java.net.InetSocketAddress;

final class VelocitTcpTunnel {
    private final EventLoop loop;
    private final InetSocketAddress origin;
    private final InetSocketAddress player;
    private final InetSocketAddress publicAddress;
    private final ProxyProtocol.Mode proxy;
    private final Runnable onClose;
    private Channel remote;
    private Channel local;
    private ByteBuf initialPayload;
    private boolean closed;

    VelocitTcpTunnel(EventLoop loop, InetSocketAddress origin, InetSocketAddress player,
                     InetSocketAddress publicAddress, ProxyProtocol.Mode proxy, Runnable onClose) {
        this.loop = loop;
        this.origin = origin;
        this.player = player;
        this.publicAddress = publicAddress;
        this.proxy = proxy;
        this.onClose = onClose;
    }

    void start(InetSocketAddress claim, byte[] token) {
        var bootstrap = socketBootstrap().handler(new ChannelInitializer<SocketChannel>() {
            @Override
            protected void initChannel(SocketChannel channel) {
                remote = channel;
                channel.pipeline().addLast("claimTimeout", new ReadTimeoutHandler(10));
                channel.pipeline().addLast("claim", new ClaimHandler());
            }
        });
        bootstrap.connect(claim).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess() || closed) {
                close();
                return;
            }
            remote.writeAndFlush(Unpooled.wrappedBuffer(token)).addListener(written -> {
                if (written.isSuccess()) {
                    remote.read();
                } else {
                    close();
                }
            });
        });
    }

    private Bootstrap socketBootstrap() {
        return new Bootstrap().group(loop).channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                .option(ChannelOption.AUTO_READ, false)
                .option(ChannelOption.TCP_NODELAY, true);
    }

    private void connectOrigin() {
        socketBootstrap().handler(new ChannelInitializer<SocketChannel>() {
            @Override
            protected void initChannel(SocketChannel channel) {
                local = channel;
                channel.pipeline().addLast(new Relay(remote));
                if (closed) {
                    channel.close();
                }
            }
        }).connect(origin).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess() || closed) {
                close();
                return;
            }
            remote.pipeline().remove("claimTimeout");
            remote.pipeline().replace("claim", "relay", new Relay(local));

            if (proxy != ProxyProtocol.Mode.OFF) {
                local.write(ProxyProtocol.tcpHeader(local.alloc(), proxy, player, publicAddress))
                        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            }
            ByteBuf payload = initialPayload == null ? Unpooled.EMPTY_BUFFER : initialPayload;
            initialPayload = null;
            local.writeAndFlush(payload).addListener(written -> {
                if (written.isSuccess()) {
                    remote.read();
                    local.read();
                } else {
                    close();
                }
            });
        });
    }

    private void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (initialPayload != null) {
            initialPayload.release();
            initialPayload = null;
        }
        if (remote != null) {
            remote.close();
        }
        if (local != null) {
            local.close();
        }
        onClose.run();
    }

    private final class ClaimHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private int remaining = 8;

        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf data) {
            int consumed = Math.min(remaining, data.readableBytes());
            data.skipBytes(consumed);
            remaining -= consumed;
            if (remaining > 0) {
                context.read();
                return;
            }
            if (data.isReadable()) {
                initialPayload = data.retain();
            }
            connectOrigin();
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            close();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            close();
        }
    }

    private final class Relay extends ChannelInboundHandlerAdapter {
        private final Channel peer;

        private Relay(Channel peer) {
            this.peer = peer;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            peer.writeAndFlush(message).addListener(written -> {
                if (written.isSuccess()) {
                    context.read();
                } else {
                    close();
                }
            });
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            close();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            close();
        }
    }
}
