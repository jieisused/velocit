# Velocit

Velocit connects a [Velocity](https://papermc.io/software/velocity) proxy to [Playit.gg](https://playit.gg). It uses the Playit v2 control protocol. The [official Minecraft plugin's compatibility matrix](https://github.com/playit-cloud/playit-minecraft-plugin#compatibility-matrix) describes its Bukkit integrations.

## Setup

1. Install the Velocit JAR in the `plugins` directory on Velocity 3.3 or newer. Use the Java runtime required by your Velocity version.
2. In `velocity.toml`, set `haproxy-protocol = true` under `[advanced]` for real Java player IPs. Bind Velocity to loopback, for example `bind = "127.0.0.1:25565"`, or restrict access to the listener to trusted senders. Velocity accepts PROXY headers on this listener.
3. Start Velocity and open the `https://playit.gg/claim/…` link printed in the console. If `plugins/velocit/config.toml` already contains a valid `PlayitSecret`, Velocit reuses it.
4. Use the public address printed beside `Playit tunnel` once the Java tunnel is ready. By default, new claims use a self-managed agent and Velocit creates the Minecraft Java tunnel automatically.

To use Java forwarding without PROXY protocol, set both `EnableIpForwarding` in the plugin config and `haproxy-protocol` in Velocity to `false`, then restart.

### Assignable agents

For manually managed TCP or UDP tunnels, set `ClaimAssignableAgent = true` in `plugins/velocit/config.toml` before opening the claim link. Restart after editing the file. The setting applies when `PlayitSecret` is empty and a claim starts.

If the server already has an assignable agent, keep its `PlayitSecret`. In the [Playit tunnel dashboard](https://playit.gg/account/setup/new-tunnel), add a **Minecraft Java** tunnel, choose that agent, and enter the local address and port printed by Velocit. Velocit picks up the new tunnel automatically.

## Compatibility

| Feature | Velocit setup |
| --- | --- |
| Minecraft Java | Reuses the Java tunnel for the Velocity listener. Self-managed agents can also create it automatically. |
| Real Java player IP | HAProxy configuration above. Supports IPv4 and IPv6 players. |
| Extra TCP | Assign a TCP tunnel in Playit with the service's local address and port. `TCPPorts` lists local ports for which Velocit should print setup instructions when an assignable agent has no tunnel. |
| UDP and Geyser | Assign a UDP or Minecraft Bedrock tunnel in Playit to the address and UDP port where Geyser listens. Velocit uses Geyser's existing listener. Geyser setup and NetherNet are outside this integration. |
| Simple Voice Chat | Assign a UDP tunnel to the voice server's address and port. Set the voice server's `voice_host` to the tunnel's public address and port. |
| Voting plugins | Assign a TCP tunnel to the vote listener and enter its public address on the voting site. Enable Playit's PROXY setting only if the vote listener expects it. |
| Dynmap / BlueMap | A raw TCP tunnel can relay an existing web listener. Certificate management and the Playit HTTPS tunnel type require a separate integration. |

Velocit reads each active tunnel's assigned local address and port from Playit. Changes in the dashboard are picked up automatically. Existing self-managed Minecraft agents can still run the Java tunnel. For additional manually assigned TCP or UDP tunnels, use an assignable agent.

## Build

Run `mvn package` with JDK 17 or newer. Install `target/velocit-1.4.0.jar`.
