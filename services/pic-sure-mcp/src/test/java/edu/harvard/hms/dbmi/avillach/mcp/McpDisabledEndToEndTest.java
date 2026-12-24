package edu.harvard.hms.dbmi.avillach.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Starts the service with no {@code picsure.mcp} setting at all, as an install that never turned it on, and checks that {@code /mcp}
 * answers 404 even to a caller holding {@code PIC_SURE_MCP}. The "on" case is the rest of the end-to-end tests, which set
 * {@code MCP_ENABLED=true}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"PICSURE_GATEWAY_URL=", "MCP_SERVICE_TOKEN=", "MCP_ADAPTER_BASE_URL="}
)
class McpDisabledEndToEndTest {

    @LocalServerPort
    private int port;

    @Test
    void mcpAnswers404WhenTheFlagIsUnsetEvenToAPrivilegedCaller() {
        assertThat(post("/mcp", "PIC_SURE_MCP").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void mcpAnswers404ToAnAnonymousCallerToo() {
        assertThat(post("/mcp", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void mcpAnswers404ToTheAiServiceTooSoTheAssistantNeedsBothSwitchesOn() {
        assertThat(post("/mcp", "ASSISTED_SEARCH", "ai-service").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void theHealthProbeStaysUp() {
        assertThat(
            RestClient.create("http://localhost:" + port).get().uri("/actuator/health/liveness").retrieve().toBodilessEntity()
                .getStatusCode().value()
        ).isEqualTo(200);
    }

    private ResponseEntity<String> post(String path, String privileges) {
        return post(path, privileges, null);
    }

    private ResponseEntity<String> post(String path, String privileges, String clientType) {
        return RestClient.create("http://localhost:" + port).post().uri(path).contentType(MediaType.APPLICATION_JSON)
            .header("Accept", "application/json, text/event-stream").headers(h -> {
                if (privileges != null) {
                    h.set("X-User-Id", "user-1");
                    h.set("X-User-Privileges", privileges);
                }
                if (clientType != null) {
                    h.set("X-Client-Type", clientType);
                }
            }).body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}").retrieve()
            .onStatus(status -> true, (r, a) -> {
            }).toEntity(String.class);
    }
}
