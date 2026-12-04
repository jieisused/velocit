package gg.playit.control;

import gg.playit.api.ApiClient;
import gg.playit.messages.ControlFeedReader;
import gg.playit.messages.ControlFeedReader.AgentRegistered;
import gg.playit.messages.ControlFeedReader.ControlFeed;
import gg.playit.messages.ControlFeedReader.Error;
import gg.playit.messages.ControlFeedReader.Pong;
import gg.playit.messages.ControlRequestWriter;
import gg.playit.messages.DecodeException;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public final class PlayitControlChannel implements Closeable {
    private static final int CONTROL_PORT = 5525;
    private static final int RECEIVE_TIMEOUT = 1_000;
    private final DatagramSocket socket;
    private final ByteBuffer requests = ByteBuffer.allocate(64);
    private final DatagramPacket incoming = new DatagramPacket(new byte[2048], 2048);
    private AgentRegistered registration;
    private long nextPing;
    private long nextKeepAlive;

    private PlayitControlChannel(DatagramSocket socket) {
        this.socket = socket;
    }

    public static PlayitControlChannel setup(ApiClient api, boolean selfManaged) throws IOException, InterruptedException {
        var routing = api.routing();
        var targets = new ArrayList<String>();
        if (!routing.disable_ip6() && routing.targets6() != null) {
            targets.addAll(routing.targets6());
        }
        targets.addAll(routing.targets4() == null ? List.of() : routing.targets4());
        IOException lastError = null;
        for (String target : targets) {
            var channel = new PlayitControlChannel(new DatagramSocket());
            try {
                channel.socket.connect(new InetSocketAddress(target, CONTROL_PORT));
                channel.socket.setSoTimeout(RECEIVE_TIMEOUT);
                channel.authenticate(api, selfManaged);
                return channel;
            } catch (IOException e) {
                lastError = e;
            } finally {
                if (channel.registration == null) {
                    channel.close();
                }
            }
        }
        throw new IOException("Unable to register with the Playit control servers", lastError);
    }

    private void authenticate(ApiClient api, boolean selfManaged) throws IOException, InterruptedException {
        Pong pong = null;
        for (int attempt = 0; attempt < 3 && pong == null; attempt++) {
            checkInterrupted();
            long now = System.currentTimeMillis();
            ControlRequestWriter.requestId(requests.clear(), 1).ping(now, null);
            send(requests);
            if (receive() instanceof Pong reply && reply.requestId == 1 && reply.requestNow == now) {
                pong = reply;
            }
        }
        if (pong == null) {
            throw new IOException("No Playit control server reply");
        }

        byte[] signed = api.register(pong, selfManaged);
        var request = ByteBuffer.allocate(Long.BYTES + signed.length);
        ControlRequestWriter.requestId(request, 2).registerBytes(signed);
        for (int attempt = 0; attempt < 4; attempt++) {
            checkInterrupted();
            send(request);
            var result = receive();
            if (result instanceof AgentRegistered registered && registered.requestId == 2) {
                registration = registered;
                return;
            }
            if (result == Error.Unauthorized || result == Error.InvalidSignature) {
                throw new IOException("Playit control registration rejected: " + result);
            }
            if (result == Error.RequestQueued || result == Error.TryAgainLater) {
                Thread.sleep(1_000);
            }
        }
        throw new IOException("Timed out registering with Playit");
    }

    public ControlFeed update() throws IOException {
        long now = System.currentTimeMillis();
        if (registration.expiresAt > 0 && now >= registration.expiresAt) {
            throw new IOException("Playit control session expired");
        }
        if (now >= nextPing) {
            nextPing = now + 5_000;
            ControlRequestWriter.requestId(requests.clear(), 3).ping(now, registration.id);
            send(requests);
        }
        if (registration.expiresAt - now < 60_000 && now >= nextKeepAlive) {
            nextKeepAlive = now + 10_000;
            ControlRequestWriter.requestId(requests.clear(), 4).keepAlive(registration.id);
            send(requests);
        }

        var result = receive();
        if (result instanceof Pong pong && pong.sessionExpireAt > 0) {
            registration.expiresAt = pong.sessionExpireAt;
        } else if (result instanceof AgentRegistered renewal) {
            registration = renewal;
        } else if (result == Error.Unauthorized || result == Error.InvalidSignature) {
            throw new IOException("Playit control session rejected: " + result);
        }
        return result;
    }

    public void requestUdp() throws IOException {
        ControlRequestWriter.requestId(requests.clear(), 5).setupUdp(registration.id);
        send(requests);
    }

    private void send(ByteBuffer packet) throws IOException {
        socket.send(new DatagramPacket(packet.array(), packet.position()));
    }

    private ControlFeed receive() throws IOException {
        try {
            incoming.setLength(incoming.getData().length);
            socket.receive(incoming);
            return ControlFeedReader.read(ByteBuffer.wrap(incoming.getData(), 0, incoming.getLength()));
        } catch (SocketTimeoutException | DecodeException | BufferUnderflowException ignored) {
            return null;
        }
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Playit control setup interrupted");
        }
    }

    @Override
    public void close() {
        socket.close();
    }
}
