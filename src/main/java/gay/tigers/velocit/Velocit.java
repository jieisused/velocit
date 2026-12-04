package gay.tigers.velocit;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import gay.tigers.velocit.configuration.Config;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;

public final class Velocit {
    private final Path dataDirectory;
    private final Logger logger;
    private PlayitAgent agent;
    private boolean shuttingDown;

    @Inject
    public Velocit(@DataDirectory Path dataDirectory, Logger logger) {
        this.dataDirectory = dataDirectory;
        this.logger = logger;
    }

    @Subscribe
    public synchronized void onListenerBound(ListenerBoundEvent event) {
        if (shuttingDown || event.getListenerType() != ListenerType.MINECRAFT) {
            return;
        }
        if (agent != null) {
            agent.updateListener(event.getAddress());
            return;
        }

        try {
            agent = new PlayitAgent(new Config(dataDirectory), event.getAddress(), logger);
            agent.start();
        } catch (IOException | IllegalArgumentException e) {
            logger.error("Unable to load Velocit configuration from {}", dataDirectory.resolve("config.toml"));
        }
    }

    @Subscribe
    public synchronized void onProxyShutdown(ProxyShutdownEvent event) {
        shuttingDown = true;
        if (agent != null) {
            agent.close();
        }
    }
}
