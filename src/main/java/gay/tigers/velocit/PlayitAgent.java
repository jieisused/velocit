package gay.tigers.velocit;

import gay.tigers.velocit.configuration.Config;
import gg.playit.api.ApiClient;
import gg.playit.api.ApiError;
import gg.playit.control.PlayitControlChannel;
import gg.playit.messages.ControlFeedReader.NewClient;
import gg.playit.messages.ControlFeedReader.UdpChannelDetails;
import gg.playit.minecraft.PlayitConnectionTracker;
import io.netty.channel.nio.NioEventLoopGroup;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

final class PlayitAgent implements AutoCloseable {
    private static final long REFRESH = Duration.ofSeconds(15).toNanos();
    private static final long CREATE_RETRY = Duration.ofMinutes(1).toNanos();
    private static final long UDP_REQUEST = Duration.ofSeconds(5).toNanos();
    private static final int RETRY_MS = 5_000;
    private final Logger logger;
    private final Config config;
    private final Thread worker;
    private final NioEventLoopGroup eventLoops = new NioEventLoopGroup(2);
    private final PlayitConnectionTracker connections = new PlayitConnectionTracker();
    private final Set<Integer> promptedPorts = new HashSet<>();
    private InetSocketAddress promptedListener;
    private long lastCreateAttempt;
    private volatile InetSocketAddress listener;
    private volatile PlayitControlChannel activeChannel;
    private volatile TunnelRoutes routes = TunnelRoutes.EMPTY;

    PlayitAgent(Config config, InetSocketAddress listener, Logger logger) {
        this.config = config;
        this.logger = logger;
        updateListener(listener);
        worker = new Thread(this::run, "velocit-playit");
        worker.setDaemon(true);
    }

    void start() {
        worker.start();
    }

    void updateListener(InetSocketAddress address) {
        InetAddress ip = address.getAddress();
        if (ip != null && ip.isAnyLocalAddress()) {
            String loopback = ip.getAddress().length == 16 ? "::1" : "127.0.0.1";
            address = new InetSocketAddress(loopback, address.getPort());
        }
        listener = address;
    }

    private void run() {
        try {
            var api = openAgent();
            if (api == null) {
                return;
            }
            while (!worker.isInterrupted()) {
                try {
                    var data = api.runData();
                    try (var control = PlayitControlChannel.setup(api, data.selfManaged());
                         var udp = new VelocitUdpTunnel(eventLoops.next(), id -> routes.byId().get(id))) {
                        activeChannel = control;
                        logger.info("Connected to Playit");
                        connect(api, data, control, udp);
                    } finally {
                        activeChannel = null;
                        routes = TunnelRoutes.EMPTY;
                    }
                } catch (IOException e) {
                    if (worker.isInterrupted()) {
                        return;
                    }
                    if (e instanceof ApiError error && error.status() == 401) {
                        logger.error("Playit could not authorize this agent. {}. Check PlayitSecret or the agent in the dashboard.", e.getMessage());
                        return;
                    }
                    logger.warn("Playit connection failed. Retrying in 5 seconds. {}", e.getMessage());
                    Thread.sleep(RETRY_MS);
                }
            }
        } catch (InterruptedException e) {
            worker.interrupt();
        } finally {
            eventLoops.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        }
    }

    private ApiClient openAgent() throws InterruptedException {
        String secret = config.settings.PlayitSecret;
        if (secret != null && !secret.isBlank()) {
            secret = secret.strip();
            if (!secret.chars().allMatch(value -> value >= 33 && value <= 126)) {
                logger.error("PlayitSecret contains invalid characters. Check config.toml and restart Velocity.");
                return null;
            }
            return new ApiClient(secret);
        }
        var api = new ApiClient(null);
        var random = new SecureRandom();
        String code = null;
        boolean linkShown = false;
        while (!worker.isInterrupted()) {
            if (code == null) {
                byte[] bytes = new byte[8];
                random.nextBytes(bytes);
                code = HexFormat.of().formatHex(bytes);
                linkShown = false;
            }
            try {
                String status = api.claimStatus(code, "Velocit 1.4.0", config.settings.ClaimAssignableAgent);
                if ("UserRejected".equals(status)) {
                    logger.warn("Playit claim rejected. Restart Velocity to generate a new claim link.");
                    return null;
                }
                if ("UserAccepted".equals(status)) {
                    String claimed = api.exchangeClaim(code);
                    if (claimed != null && !claimed.isBlank()) {
                        config.settings.PlayitSecret = claimed;
                        try {
                            config.save();
                        } catch (IOException e) {
                            logger.error("Could not save PlayitSecret to config.toml. Fix the file permissions before restarting Velocity.");
                        }
                        return new ApiClient(claimed);
                    }
                }
                if (!linkShown && ("WaitingForUserVisit".equals(status) || "WaitingForUser".equals(status))) {
                    logger.info("Link this Velocity server at https://playit.gg/claim/{}", code);
                    linkShown = true;
                }
            } catch (ApiError e) {
                switch (e.reason()) {
                    case "CodeExpired", "InvalidCode", "CodeNotFound" -> code = null;
                    case "UserRejected" -> {
                        logger.warn("Playit claim rejected. Restart Velocity to generate a new claim link.");
                        return null;
                    }
                    default -> logger.warn("Playit claim request failed. {}", e.getMessage());
                }
            } catch (IOException e) {
                logger.warn("Playit claim request failed. {}", e.getMessage());
            }
            Thread.sleep(3_000);
        }
        return null;
    }

    private void connect(ApiClient api, ApiClient.RunData data, PlayitControlChannel control, VelocitUdpTunnel udp)
            throws IOException, InterruptedException {
        var bound = listener;
        refresh(api, data, bound);
        long now = System.nanoTime();
        long nextRefresh = now + REFRESH;
        long nextUdp = now;
        while (!worker.isInterrupted()) {
            now = System.nanoTime();
            if (now - nextRefresh >= 0 || !bound.equals(listener)) {
                bound = listener;
                nextRefresh = now + REFRESH;
                try {
                    refresh(api, api.runData(), bound);
                } catch (ApiError e) {
                    if (e.status() == 401) {
                        throw e;
                    }
                    logger.warn("Could not refresh Playit tunnels. {}", e.getMessage());
                } catch (IOException e) {
                    logger.warn("Could not refresh Playit tunnels. {}", e.getMessage());
                }
            }
            if (routes.hasUdp() && now - nextUdp >= 0 && udp.needsDetails()) {
                control.requestUdp();
                nextUdp = now + UDP_REQUEST;
            }
            var message = control.update();
            if (message instanceof NewClient client) {
                accept(client);
            } else if (message instanceof UdpChannelDetails details) {
                udp.configure(details.address().toAddress(), details.token());
            }
        }
    }

    private void refresh(ApiClient api, ApiClient.RunData data, InetSocketAddress bound) throws InterruptedException {
        var updated = TunnelRoutes.from(data, bound, config.settings.EnableIpForwarding);
        for (var entry : updated.byId().entrySet()) {
            var route = entry.getValue();
            if (route.displayAddress() != null && !route.equals(routes.byId().get(entry.getKey()))) {
                logger.info("Playit tunnel {} -> {}:{}", route.displayAddress(), route.host(), route.basePort());
            }
        }
        routes = updated;

        List<ApiClient.PendingTunnel> pending = data.pending() == null ? List.of() : data.pending();
        boolean javaMissing = !updated.tcpPorts().contains(bound.getPort()) && pending.stream().noneMatch(tunnel ->
                TunnelRoutes.JAVA_NAME.equals(tunnel.name()) || TunnelRoutes.JAVA_TYPE.equals(tunnel.tunnel_type()));
        if (!data.selfManaged()) {
            guideAssignableAgent(data.agent_id(), bound, updated, javaMissing);
            return;
        }

        long now = System.nanoTime();
        if (!javaMissing || (lastCreateAttempt != 0 && now - lastCreateAttempt < CREATE_RETRY)) {
            return;
        }
        lastCreateAttempt = now;
        try {
            api.createMinecraftTunnel(data, TunnelRoutes.JAVA_NAME);
        } catch (IOException e) {
            logger.warn("Could not create the Playit Java tunnel for local TCP port {}. {}", bound.getPort(), e.getMessage());
        }
    }

    private void guideAssignableAgent(String agentId, InetSocketAddress bound, TunnelRoutes updated, boolean javaMissing) {
        if (!bound.equals(promptedListener)) {
            promptedPorts.clear();
            promptedListener = bound;
        }
        var missing = new LinkedHashSet<Integer>();
        if (javaMissing) {
            missing.add(bound.getPort());
        }
        if (config.settings.TCPPorts != null) {
            for (int port : config.settings.TCPPorts) {
                if (port > 0 && port <= 65_535 && port != bound.getPort() && !updated.tcpPorts().contains(port)) {
                    missing.add(port);
                }
            }
        }
        promptedPorts.retainAll(missing);
        for (int port : missing) {
            if (promptedPorts.add(port)) {
                String type = port == bound.getPort() ? "Minecraft Java" : "TCP";
                logger.info("Create a {} tunnel at https://playit.gg/account/setup/new-tunnel for Playit agent {}. "
                        + "Set Local Address to {} and Local Port to {}.", type, agentId, bound.getHostString(), port);
            }
        }
    }

    private void accept(NewClient client) throws IOException {
        var route = routes.byId().get(client.tunnelId);
        if (route == null || !route.tcp()) {
            return;
        }
        var target = route.target(client.portOffset);
        if (target == null) {
            return;
        }
        var peer = client.peerAddr.toAddress();
        var endpoint = client.connectAddr.toAddress();
        var claim = client.claimAddress.toAddress();
        String key = Long.toUnsignedString(client.tunnelId) + "/" + peer + "/" + endpoint;
        if (connections.addConnection(key)) {
            new VelocitTcpTunnel(eventLoops.next(), target, peer, endpoint, route.proxy(),
                    () -> connections.removeConnection(key)).start(claim, client.claimToken);
        }
    }

    @Override
    public void close() {
        worker.interrupt();
        var current = activeChannel;
        if (current != null) {
            current.close();
        }
    }
}
