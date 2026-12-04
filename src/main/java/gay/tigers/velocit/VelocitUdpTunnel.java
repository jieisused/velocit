package gay.tigers.velocit;

import gg.playit.messages.UdpFlow;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

final class VelocitUdpTunnel implements AutoCloseable {
    private static final int MAX_DATAGRAM = 65_507;
    private static final int MAX_FLOWS = 1024;
    private static final int NEW_FLOWS_PER_SECOND = 64;
    private static final long IDLE = Duration.ofSeconds(90).toNanos();
    private static final long KEEP_ALIVE = Duration.ofSeconds(10).toNanos();
    private static final long DETAILS_TIMEOUT = Duration.ofSeconds(15).toNanos();

    private final EventLoop loop;
    private final LongFunction<TunnelRoutes.Route> routes;
    private final Map<FlowKey, Client> clients = new HashMap<>();
    private final ScheduledFuture<?> timer;
    private Channel relay;
    private InetSocketAddress relayAddress;
    private byte[] token;
    private long nextKeepAlive;
    private long newFlowsWindow = System.nanoTime();
    private int newFlows;
    private boolean binding;
    private boolean closed;
    private volatile long lastEstablished;

    VelocitUdpTunnel(EventLoop loop, LongFunction<TunnelRoutes.Route> routes) {
        this.loop = loop;
        this.routes = routes;
        this.timer = loop.scheduleWithFixedDelay(this::maintain, 1, 1, TimeUnit.SECONDS);
    }

    boolean needsDetails() {
        long last = lastEstablished;
        return last == 0 || System.nanoTime() - last >= DETAILS_TIMEOUT;
    }

    void configure(InetSocketAddress address, byte[] token) {
        loop.execute(() -> {
            if (closed) {
                return;
            }
            if (!address.equals(relayAddress)) {
                clients.values().forEach(Client::close);
                clients.clear();
                lastEstablished = 0;
            }
            relayAddress = address;
            this.token = token;
            if (relay != null) {
                establish();
            } else if (!binding) {
                bind();
            }
        });
    }

    private Bootstrap bootstrap() {
        return new Bootstrap().group(loop).channel(NioDatagramChannel.class)
                .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65_535));
    }

    private void bind() {
        binding = true;
        bootstrap().handler(new SimpleChannelInboundHandler<DatagramPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext context, DatagramPacket packet) {
                if (!closed && packet.sender().equals(relayAddress)) {
                    receive(packet.content());
                }
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
                // The relay can recover once Playit supplies new channel details.
            }
        }).bind(0).addListener((ChannelFutureListener) future -> {
            binding = false;
            if (future.isSuccess()) {
                if (closed) {
                    future.channel().close();
                } else {
                    relay = future.channel();
                    establish();
                }
            }
        });
    }

    private void establish() {
        nextKeepAlive = System.nanoTime() + KEEP_ALIVE;
        relay.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(token), relayAddress));
    }

    private void maintain() {
        long now = System.nanoTime();
        if (relay != null && now - nextKeepAlive >= 0) {
            establish();
        }
        var iterator = clients.values().iterator();
        while (iterator.hasNext()) {
            var client = iterator.next();
            if (now - client.lastSeen >= IDLE || !client.isCurrent()) {
                iterator.remove();
                client.close();
            }
        }
    }

    private void receive(ByteBuf data) {
        var packet = data.nioBuffer();
        if (UdpFlow.isEstablished(packet)) {
            lastEstablished = System.nanoTime();
            return;
        }
        var flow = UdpFlow.read(packet);
        if (flow == null) {
            return;
        }
        var route = routes.apply(flow.tunnelId());
        var target = route == null || !route.udp() ? null : route.target(flow.portOffset());
        if (target == null) {
            return;
        }
        var key = new FlowKey(flow.tunnelId(), flow.peer(), flow.endpoint(), flow.portOffset());
        var client = clients.get(key);
        if (client != null && !client.matches(route, target)) {
            clients.remove(key);
            client.close();
            client = null;
        }
        int length = data.readableBytes() - flow.footerLength();
        boolean fresh = client == null;
        if (fresh) {
            if (!allowNewFlow()) {
                return;
            }
            client = new Client(key, target, route.proxy());
            clients.put(key, client);
        }
        client.flow = flow;
        client.lastSeen = System.nanoTime();
        client.send(data.retainedSlice(data.readerIndex(), length));
        if (fresh) {
            client.connect();
        }
    }

    private boolean allowNewFlow() {
        long now = System.nanoTime();
        if (now - newFlowsWindow >= TimeUnit.SECONDS.toNanos(1)) {
            newFlowsWindow = now;
            newFlows = 0;
        }
        if (clients.size() >= MAX_FLOWS || newFlows >= NEW_FLOWS_PER_SECOND) {
            return false;
        }
        newFlows++;
        return true;
    }

    @Override
    public void close() {
        loop.execute(() -> {
            closed = true;
            timer.cancel(false);
            if (relay != null) {
                relay.close();
            }
            clients.values().forEach(Client::close);
            clients.clear();
        });
    }

    private record FlowKey(long tunnel, InetSocketAddress peer, InetSocketAddress endpoint, int offset) {}

    private final class Client extends SimpleChannelInboundHandler<DatagramPacket> {
        private final FlowKey key;
        private final InetSocketAddress target;
        private final ProxyProtocol.Mode proxy;
        private UdpFlow flow;
        private Channel socket;
        private ByteBuf firstPacket;
        private long lastSeen;
        private boolean clientClosed;

        private Client(FlowKey key, InetSocketAddress target, ProxyProtocol.Mode proxy) {
            this.key = key;
            this.target = target;
            this.proxy = proxy;
        }

        private void connect() {
            bootstrap().handler(this).connect(target).addListener((ChannelFutureListener) result -> {
                if (!result.isSuccess()) {
                    clients.remove(key, this);
                    close();
                    return;
                }
                socket = result.channel();
                if (clientClosed) {
                    socket.close();
                    return;
                }
                if (proxy == ProxyProtocol.Mode.V2) {
                    socket.writeAndFlush(ProxyProtocol.v2Header(socket.alloc(), key.peer(), key.endpoint(), true));
                }
                var payload = firstPacket;
                firstPacket = null;
                if (payload != null) {
                    send(payload);
                }
            });
        }

        private boolean isCurrent() {
            var route = routes.apply(key.tunnel());
            return route != null && route.udp() && matches(route, route.target(key.offset()));
        }

        private boolean matches(TunnelRoutes.Route route, InetSocketAddress address) {
            return target.equals(address) && proxy == route.proxy();
        }

        private void send(ByteBuf payload) {
            if (socket != null) {
                if (proxy == ProxyProtocol.Mode.V2_PER_PACKET) {
                    var header = ProxyProtocol.v2Header(socket.alloc(), key.peer(), key.endpoint(), true);
                    payload = Unpooled.wrappedBuffer(header, payload);
                }
                if (payload.readableBytes() <= MAX_DATAGRAM) {
                    socket.writeAndFlush(payload);
                } else {
                    payload.release();
                }
            } else if (firstPacket == null) {
                firstPacket = payload;
            } else {
                payload.release();
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, DatagramPacket packet) {
            if (clientClosed || !isCurrent() || packet.content().readableBytes() + flow.footerLength() > MAX_DATAGRAM) {
                return;
            }
            lastSeen = System.nanoTime();
            var response = Unpooled.wrappedBuffer(packet.content().retain(), Unpooled.wrappedBuffer(flow.replyFooter()));
            relay.writeAndFlush(new DatagramPacket(response, relayAddress));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            // A local UDP service may be temporarily offline.
        }

        private void close() {
            clientClosed = true;
            if (socket != null) {
                socket.close();
            }
            if (firstPacket != null) {
                firstPacket.release();
                firstPacket = null;
            }
        }
    }
}
