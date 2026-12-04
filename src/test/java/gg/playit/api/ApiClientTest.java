package gg.playit.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

class ApiClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sendsClaimTypeRequestedByConfiguration() throws Exception {
        try (var api = new FakeApi(200, """
                {"status":"success","data":"WaitingForUserVisit"}
                """)) {
            var client = api.client(null);
            assertEquals("WaitingForUserVisit", client.claimStatus("sample", "Velocit", false));
            assertEquals("WaitingForUserVisit", client.claimStatus("sample", "Velocit", true));
            var first = api.requests.remove();
            assertEquals("/claim/setup", first.path());
            assertNull(first.authorization());
            assertEquals("self-managed", first.body().get("agent_type").asText());
            assertEquals("assignable", api.requests.remove().body().get("agent_type").asText());
        }
    }

    @Test
    void assignableAgentSkipsCreationAndSelfManagedUsesOfficialEndpoint() throws Exception {
        try (var api = new FakeApi(200, """
                {"status":"success","data":{"id":"test-tunnel"}}
                """)) {
            var client = api.client("test-agent-key");
            assertThrows(IllegalArgumentException.class, () -> client.createMinecraftTunnel(agent(false), "Velocit Java"));
            assertTrue(api.requests.isEmpty());

            client.createMinecraftTunnel(agent(true), "Velocit Java");
            var request = api.requests.remove();
            assertEquals("/v1/tunnels/create", request.path());
            assertEquals("agent-key test-agent-key", request.authorization());
            assertEquals("minecraft-java", request.body().at("/protocol/details").asText());
            assertEquals("test-agent", request.body().at("/origin/data/agent_id").asText());
            assertTrue(request.body().at("/origin/data/config/fields").isArray());
        }
    }

    @Test
    void preservesPlayitAuthorizationReason() throws Exception {
        try (var api = new FakeApi(401, """
                {"status":"error","data":{"type":"auth","message":"AgentNotSelfManaged"}}
                """)) {
            var client = api.client("test-agent-key");
            var error = assertThrows(ApiError.class, () -> client.createMinecraftTunnel(agent(true), "Velocit Java"));
            assertEquals(401, error.status());
            assertEquals("AgentNotSelfManaged", error.reason());
        }
    }

    private static ApiClient.RunData agent(boolean selfManaged) {
        return new ApiClient.RunData("test-agent", List.of(), List.of(), new ApiClient.Permissions(selfManaged));
    }

    private record Request(String path, JsonNode body, String authorization) {}

    private static final class FakeApi implements AutoCloseable {
        private final HttpServer server;
        private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();

        private FakeApi(int status, String response) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    requests.add(new Request(exchange.getRequestURI().getPath(),
                            JSON.readTree(exchange.getRequestBody()), exchange.getRequestHeaders().getFirst("Authorization")));
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
        }

        private ApiClient client(String key) {
            return new ApiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), key);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
