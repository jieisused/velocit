package gg.playit.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import gg.playit.messages.ControlFeedReader.Pong;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class ApiClient {
    private static final URI API = URI.create("https://api.playit.gg");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI baseUrl;
    private final String secret;

    public ApiClient(String secret) {
        this(API, secret);
    }

    ApiClient(URI baseUrl, String secret) {
        this.baseUrl = baseUrl;
        this.secret = secret;
    }

    public String claimStatus(String code, String version, boolean assignable) throws IOException, InterruptedException {
        String type = assignable ? "assignable" : "self-managed";
        return call("/claim/setup", Map.of("code", code, "agent_type", type, "version", version), String.class);
    }

    public String exchangeClaim(String code) throws IOException, InterruptedException {
        return call("/claim/exchange", Map.of("code", code), Secret.class).secret_key();
    }

    public RunData runData() throws IOException, InterruptedException {
        var data = call("/v1/agents/rundata", Map.of(), RunData.class);
        if (data.agent_id() == null || data.agent_id().isBlank()) {
            throw new IOException("Playit response is missing the agent ID");
        }
        return data;
    }

    public Routing routing() throws IOException, InterruptedException {
        return call("/agents/routing/get", Map.of(), Routing.class);
    }

    public byte[] register(Pong pong, boolean selfManaged) throws IOException, InterruptedException {
        // Use the protocol identities published by Playit's Minecraft plugin and assignable agent.
        var version = selfManaged
                ? new AgentVersion("f4e73f52-f35c-4f18-9ab2-3aaa5c4488c1", 1, 1, 2)
                : new AgentVersion("308943e8-faef-4835-a2ba-270351f72aa3", 2, 1, 0);
        var result = call("/proto/register", Map.of(
                "proto_version", 2, "version", version, "platform", "minecraft-plugin",
                "client_addr", pong.clientAddr.toString(), "tunnel_addr", pong.tunnelAddr.toString()), SignedKey.class);
        try {
            if (result.key() == null || result.key().isBlank()) {
                throw new IOException("Playit response is missing the registration key");
            }
            return HexFormat.of().parseHex(result.key());
        } catch (IllegalArgumentException e) {
            throw new IOException("Playit returned an invalid registration key", e);
        }
    }

    public void createMinecraftTunnel(RunData agent, String name)
            throws IOException, InterruptedException {
        if (!agent.selfManaged()) {
            throw new IllegalArgumentException("Minecraft tunnel creation requires a self-managed agent");
        }
        call("/v1/tunnels/create", Map.of(
                "name", name, "protocol", Map.of("type", "tunnel-type", "details", "minecraft-java"),
                "origin", Map.of("type", "agent", "data",
                        Map.of("agent_id", agent.agent_id(), "config", Map.of("fields", List.of()))),
                "endpoint", Map.of("type", "region", "details", Map.of("region", "global")),
                "enabled", true), JsonNode.class);
    }

    private <T> T call(String path, Object body, Class<T> result) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(TIMEOUT)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (secret != null) {
            request.header("Authorization", "agent-key " + secret);
        }

        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        JsonNode envelope;
        try {
            envelope = JSON.readTree(response.body());
        } catch (IOException e) {
            if (status != 200) {
                throw new ApiError(path, status, "");
            }
            throw new IOException("Invalid JSON in Playit response to " + path);
        }
        if (envelope == null || status != 200 || !"success".equals(envelope.path("status").asText())) {
            var data = envelope == null ? null : envelope.path("data");
            if (data != null && "auth".equals(data.path("type").asText())) {
                data = data.path("message");
            }
            // Playit failure enums are identifiers. Avoid including arbitrary response bodies in logs.
            String reason = data != null && data.isTextual() && data.asText().matches("[A-Za-z][A-Za-z0-9_]{0,79}")
                    ? data.asText() : "";
            throw new ApiError(path, status, reason);
        }
        var data = envelope.get("data");
        if (data == null || data.isNull()) {
            throw new IOException("Missing data in Playit response to " + path);
        }
        try {
            return JSON.treeToValue(data, result);
        } catch (IOException e) {
            throw new IOException("Unexpected data in Playit response to " + path);
        }
    }

    private record Secret(String secret_key) {}
    private record SignedKey(String key) {}
    private record AgentVersion(String variant_id, int version_major, int version_minor, int version_patch) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Routing(List<String> targets4, List<String> targets6, boolean disable_ip6) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RunData(String agent_id, List<Tunnel> tunnels, List<PendingTunnel> pending, Permissions permissions) {
        public boolean selfManaged() {
            return permissions != null && permissions.is_self_managed();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Permissions(boolean is_self_managed) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PendingTunnel(String name, String tunnel_type) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Tunnel(long internal_id, String name, String display_address, String port_type, int port_count,
                         String tunnel_type, TunnelConfig agent_config, String disabled_reason) {
        public String field(String name) {
            if (agent_config != null && agent_config.fields() != null) {
                for (var field : agent_config.fields()) {
                    if (name.equals(field.name())) {
                        return field.value();
                    }
                }
            }
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TunnelConfig(List<ConfigField> fields) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConfigField(String name, String value) {}
}
