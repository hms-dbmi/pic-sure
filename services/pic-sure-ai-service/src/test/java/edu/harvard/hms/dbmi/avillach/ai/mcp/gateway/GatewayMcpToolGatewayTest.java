package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

import edu.harvard.hms.dbmi.avillach.ai.chat.CallerContext;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GatewayMcpToolGateway} speaks plain JSON-RPC over HTTP to the gateway's {@code /mcp} route, exactly as {@code pic-sure-mcp}'s own
 * {@code McpProtocolIT} drives it: a stateless POST per call, {@code structuredContent} on success, {@code isError}/{@code content[0].text}
 * or a JSON-RPC {@code error} on failure -- and {@link ToolResult} must never throw back out of {@link GatewayMcpToolGateway#callTool}.
 */
class GatewayMcpToolGatewayTest {

    private static final String RPC_OK = """
        {"jsonrpc":"2.0","id":0,"result":{}}""";

    private WireMockServer server;
    private GatewayMcpToolGateway gateway;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        WireMock.configureFor(server.port());
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))).willReturn(okRpc(RPC_OK))
        );
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("notifications/initialized")))
                .willReturn(aResponse().withStatus(202))
        );
        gateway = new GatewayMcpToolGateway(
            server.baseUrl(), "ai-token", true, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(130)
        );
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    @Test
    void listToolsParsesToolDefinitionsFromToolsList() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"result":{"tools":[
               {"name":"search_concepts","description":"Search the dictionary.","inputSchema":{"type":"object"}}]}}""")));

        List<ToolDefinition> tools = gateway.listTools(callerWith("Bearer caller-token", "req-1"));

        assertEquals(1, tools.size());
        assertEquals("search_concepts", tools.get(0).name());
        assertEquals("Search the dictionary.", tools.get(0).description());
    }

    @Test
    void handshakeAndListToolsReplayTheCallersAuthorization() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")));

        gateway.listTools(callerWith("Bearer caller-token", "req-1"));

        for (String method : List.of("initialize", "notifications/initialized", "tools/list")) {
            server.verify(
                postRequestedFor(urlEqualTo("/mcp")).withHeader("Authorization", equalTo("Bearer caller-token"))
                    .withRequestBody(matchingJsonPath("$.method", equalTo(method)))
            );
        }
    }

    @Test
    void everyCallCarriesTheServiceTokenAlongsideTheCallersAuthorization() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")));

        gateway.listTools(callerWith("Bearer caller-token", "req-1"));

        for (String method : List.of("initialize", "notifications/initialized", "tools/list")) {
            server.verify(
                postRequestedFor(urlEqualTo("/mcp")).withHeader("X-PIC-SURE-AI-TOKEN", equalTo("ai-token"))
                    .withHeader("Authorization", equalTo("Bearer caller-token"))
                    .withRequestBody(matchingJsonPath("$.method", equalTo(method)))
            );
        }
    }

    @Test
    void anAuthorizedCallersSearchIsLimitedToTheirStudies() {
        callSearchAs(new CallerContext("Bearer caller-token", "req-1", "user-1", "authorized"));

        server.verify(
            postRequestedFor(urlEqualTo("/mcp")).withHeader("X-PIC-SURE-Search-Scope", equalTo("consented"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
        );
    }

    @Test
    void anOpenAccessCallersSearchIsNotLimited() {
        callSearchAs(new CallerContext("Bearer caller-token", "req-1", "user-1", "authorized").asOpenAccess());

        server.verify(
            postRequestedFor(urlEqualTo("/mcp")).withoutHeader("X-PIC-SURE-Search-Scope")
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
        );
    }

    private void callSearchAs(CallerContext caller) {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"result":{"isError":false,"structuredContent":{"total":1}}}""")));
        gateway.callTool("search_concepts", "{}", caller);
    }

    @Test
    void aBlankServiceTokenFailsFastAtStartupWhenTheAssistantIsEnabled() {
        assertThrows(
            IllegalStateException.class,
            () -> new GatewayMcpToolGateway(
                server.baseUrl(), " ", true, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(130)
            )
        );
    }

    @Test
    void aBlankGatewayUrlFailsFastAtStartupWhenTheAssistantIsEnabled() {
        assertThrows(
            IllegalStateException.class,
            () -> new GatewayMcpToolGateway(
                " ", "ai-token", true, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(130)
            )
        );
    }

    @Test
    void aBlankGatewayUrlDoesNotStopADisabledAssistantStarting() {
        assertDoesNotThrow(
            () -> new GatewayMcpToolGateway(
                "", "", false, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(130)
            )
        );
    }

    @Test
    void aBlankServiceTokenDoesNotStopADisabledAssistantStarting() {
        assertDoesNotThrow(
            () -> new GatewayMcpToolGateway(
                server.baseUrl(), " ", false, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(130)
            )
        );
    }

    @Test
    void callToolSuccessReadsStructuredContent() {
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("search_concepts"))).willReturn(okRpc("""
                    {"jsonrpc":"2.0","id":2,"result":{"isError":false,"structuredContent":{"total":1}}}"""))
        );

        ToolResult result = gateway.callTool("search_concepts", "{\"query\":\"bmi\"}", callerWith("Bearer caller-token", "req-1"));

        assertFalse(result.error());
        assertEquals("{\"total\":1}", result.content());
        server.verify(
            postRequestedFor(urlEqualTo("/mcp")).withHeader("Authorization", equalTo("Bearer caller-token"))
                .withHeader("X-Request-Id", equalTo("req-1")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
        );
    }

    @Test
    void callToolToolLevelFailureBecomesAToolResultFailureNotAnException() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"result":{"isError":true,"content":[{"type":"text","text":"The query service is unavailable."}]}}""")));

        ToolResult result = gateway.callTool("count_participants", "{}", callerWith("Bearer caller-token", "req-1"));

        assertTrue(result.error());
        assertEquals("The query service is unavailable.", result.content());
    }

    @Test
    void callToolTransportLevelJsonRpcErrorBecomesAToolResultFailure() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"error":{"code":-32602,"message":"Unknown tool: bogus_tool"}}""")));

        ToolResult result = gateway.callTool("bogus_tool", "{}", callerWith("Bearer caller-token", "req-1"));

        assertTrue(result.error());
        assertEquals("Unknown tool: bogus_tool", result.content());
    }

    @Test
    void callToolOnTransportFailureBecomesAToolResultFailureNotAnException() {
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .willReturn(aResponse().withStatus(500))
        );

        ToolResult result = gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-token", "req-1"));

        assertTrue(result.error());
    }

    @Test
    void aJsonRpcErrorOnInitializeFailsTheHandshakeAndTheNextCallRetriesIt() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":0,"error":{"code":-32603,"message":"not ready"}}""")));
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")));
        CallerContext caller = callerWith("Bearer caller-token", "req-1");

        assertThrows(RestClientException.class, () -> gateway.listTools(caller));
        server.verify(0, postRequestedFor(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))));

        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))).willReturn(okRpc(RPC_OK))
        );
        gateway.listTools(caller);

        server.verify(2, postRequestedFor(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))));
        server.verify(1, postRequestedFor(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))));
    }

    @Test
    void listToolsThrowsOnAJsonRpcErrorRatherThanReturningNoTools() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"error":{"code":-32603,"message":"Internal error"}}""")));

        IllegalStateException e =
            assertThrows(IllegalStateException.class, () -> gateway.listTools(callerWith("Bearer caller-token", "req-1")));

        assertTrue(e.getMessage().contains("Internal error"), e.getMessage());
    }

    @Test
    void onlyACountCallGetsTheLongerReadTimeout() {
        GatewayMcpToolGateway timed = new GatewayMcpToolGateway(
            server.baseUrl(), "ai-token", true, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(5)
        );
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list")))
                .willReturn(okRpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}"))
        );
        server
            .stubFor(
                post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(
                    okRpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"42\"}]}}")
                        .withFixedDelay(2000)
                )
            );
        // The handshake goes first, so the timed calls below differ only in which read timeout they get.
        assertTrue(timed.listTools(callerWith("Bearer caller-token", "req-1")).isEmpty());

        assertTrue(
            timed.callTool("search_concepts", "{}", callerWith("Bearer caller-token", "req-1")).error(),
            "a dictionary call keeps the short read timeout"
        );
        for (String count : List.of("count_participants", "authorized_cross_count", "authorized_study_counts")) {
            assertEquals("42", timed.callTool(count, "{}", callerWith("Bearer caller-token", "req-1")).content(), count);
        }
    }

    @Test
    void aCountThatTimesOutSaysNotToRunItAgain() {
        GatewayMcpToolGateway timed = new GatewayMcpToolGateway(
            server.baseUrl(), "ai-token", true, new ObjectMapper(), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(500)
        );
        server
            .stubFor(
                post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(
                    okRpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"42\"}]}}")
                        .withFixedDelay(1500)
                )
            );

        ToolResult result = timed.callTool("authorized_cross_count", "{}", callerWith("Bearer caller-token", "req-1"));

        assertTrue(result.error());
        assertTrue(result.content().contains("Do not run the same count again"), result.content());
    }

    @Test
    void callToolSuccessWithOnlyTextContentReadsTheText() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"result":{"isError":false,"content":[{"type":"text","text":"{\\"total\\":3}"}]}}""")));

        ToolResult result = gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-token", "req-1"));

        assertFalse(result.error());
        assertEquals("{\"total\":3}", result.content());
    }

    @Test
    void aFailedHandshakeBecomesTheGenericFailureAndIsRetriedOnTheNextCall() {
        server.stubFor(
            post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize")))
                .willReturn(aResponse().withStatus(502).withBody("upstream http://internal-host:8080 refused"))
        );

        ToolResult first = gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-token", "req-1"));
        gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-token", "req-2"));

        assertTrue(first.error());
        assertFalse(first.content().contains("internal-host"), "the raw transport error must not reach the model: " + first.content());
        server.verify(2, postRequestedFor(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))));
    }

    @Test
    void differentCallersAuthorizationHeadersAreNeverMixedUp() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"result":{"isError":false,"structuredContent":{}}}""")));

        gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-a", "req-a"));
        gateway.callTool("search_concepts", "{}", callerWith("Bearer caller-b", "req-b"));

        server.verify(postRequestedFor(urlEqualTo("/mcp")).withHeader("Authorization", equalTo("Bearer caller-a")));
        server.verify(postRequestedFor(urlEqualTo("/mcp")).withHeader("Authorization", equalTo("Bearer caller-b")));
    }

    /**
     * The "no token-issuing call in the request path" guard, at the wire: a full list-then-call sequence makes only {@code POST /mcp}
     * requests, every one of them carrying the caller's {@code Authorization} header byte for byte. A login, token-exchange or refresh call
     * would show up here as a request to another path or with a different header, and fail.
     */
    @Test
    void everyOutboundRequestIsAPostToMcpWithTheCallersUnmodifiedAuthorization() {
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/list"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")));
        server.stubFor(post(urlEqualTo("/mcp")).withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))).willReturn(okRpc("""
            {"jsonrpc":"2.0","id":2,"result":{"isError":false,"structuredContent":{}}}""")));
        String authorization = "Bearer picsure_s_caller.jwt.value";

        gateway.listTools(callerWith(authorization, "req-1"));
        gateway.callTool("search_concepts", "{}", callerWith(authorization, "req-2"));

        assertTrue(server.findAllUnmatchedRequests().isEmpty(), "a request reached a path or shape the test did not expect");
        var requests = server.getAllServeEvents().stream().map(event -> event.getRequest()).toList();
        assertFalse(requests.isEmpty());
        for (var request : requests) {
            assertEquals("POST", request.getMethod().getName());
            assertEquals("/mcp", request.getUrl());
            assertEquals(authorization, request.getHeader("Authorization"));
        }
    }

    private static CallerContext callerWith(String authorization, String requestId) {
        return new CallerContext(authorization, requestId, null);
    }

    private static ResponseDefinitionBuilder okRpc(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }
}
