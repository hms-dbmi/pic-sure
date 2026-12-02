package edu.harvard.hms.dbmi.avillach.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Starts the service without {@code MCP_ENABLED}, as an install that never turned it on, and checks that {@code /mcp} answers 404 even to a
 * caller holding {@code PIC_SURE_MCP}. The "on" case is the rest of the end-to-end tests, which set {@code MCP_ENABLED=true}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"PICSURE_GATEWAY_URL=http://gateway.test:8080", "MCP_SERVICE_TOKEN=test-mcp-token",
        "MCP_ADAPTER_BASE_URL=https://picsure.test"}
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

    private ResponseEntity<String> post(String path, String privileges) {
        return RestClient.create("http://localhost:" + port).post().uri(path).contentType(MediaType.APPLICATION_JSON)
            .header("Accept", "application/json, text/event-stream").headers(h -> {
                if (privileges != null) {
                    h.set("X-User-Id", "user-1");
                    h.set("X-User-Privileges", privileges);
                }
            }).body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}").retrieve()
            .onStatus(status -> true, (r, a) -> {
            }).toEntity(String.class);
    }
}
