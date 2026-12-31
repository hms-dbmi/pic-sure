package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import edu.harvard.hms.dbmi.avillach.ai.chat.CallerContext;
import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.commons.audit.VerifiedCaller;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.commons.request.LogSanitizer;
import edu.harvard.hms.dbmi.avillach.commons.request.RequestIdFilter;

/**
 * The real {@link McpToolGateway}: a plain JSON-RPC-over-HTTP client against {@code pic-sure-mcp}'s stateless streamable-HTTP transport,
 * reached through the gateway's {@code /mcp} route. Active when {@code picsure.ai.mcp.mode=gateway}.
 *
 * <p>Deliberately hand-rolled rather than built on the official MCP Java SDK client, the same trade-off {@code ConverseHttpModelClient}
 * already makes on the model side: the server's transport is stateless (no {@code Mcp-Session-Id}, confirmed by {@code pic-sure-mcp}'s
 * {@code McpProtocolIT}), and the caller's identity changes on every chat request, which doesn't fit a singleton SDK session cleanly. A
 * plain {@code RestClient} POST per call, with the caller's headers attached per call, is simpler and gives full control.
 *
 * <p>The {@code initialize}/{@code notifications/initialized} handshake is done once, lazily, and not repeated after it succeeds --
 * {@code tools/list} and {@code tools/call} are then independent, per-call, caller-scoped requests. The server holds no per-caller state,
 * but the gateway introspects every {@code /mcp} request, so the handshake replays the triggering caller's token like any other call.
 *
 * <p>Every call also carries {@value #SERVICE_TOKEN_HEADER}. The gateway verifies it and then asks PSAMA whether the user may use the
 * assistant ({@code ASSISTED_SEARCH}) instead of whether they may use {@code /mcp} ({@code PIC_SURE_MCP}), and {@code pic-sure-mcp} admits
 * the call as {@code ai-service}. Without a valid token the same call needs {@code PIC_SURE_MCP} like any other client.
 */
@Component
@ConditionalOnProperty(prefix = "picsure.ai.mcp", name = "mode", havingValue = "gateway", matchIfMissing = true)
public class GatewayMcpToolGateway implements McpToolGateway {

    private static final Logger log = LoggerFactory.getLogger(GatewayMcpToolGateway.class);

    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final MediaType EVENT_STREAM = MediaType.valueOf("text/event-stream");
    private static final String UNAVAILABLE = "The dictionary/query service is unavailable right now. Try again shortly.";
    /** A count that times out would do the same work again, so unlike {@link #UNAVAILABLE} this caps retries. */
    private static final String COUNT_UNAVAILABLE =
        "The count did not finish in time, or the query service could not be reached. Do not run "
            + "the same count again in this turn; tell the researcher, or try a narrower query.";

    /** Header carrying the shared secret that tells the gateway a {@code /mcp} call comes from this service. */
    static final String SERVICE_TOKEN_HEADER = VerifiedCaller.AI_SERVICE_TOKEN_HEADER;

    /**
     * Header asking pic-sure-mcp to limit dictionary searches to the caller's studies, with {@link #CONSENTED_SCOPE}. The names are its.
     */
    static final String SEARCH_SCOPE_HEADER = "X-PIC-SURE-Search-Scope";

    /** The value of {@link #SEARCH_SCOPE_HEADER} that limits the search. */
    static final String CONSENTED_SCOPE = "consented";

    /**
     * The count tools, open and authorized, which can take far longer than a dictionary call, so they get the count read timeout. The names
     * are pic-sure-mcp's.
     */
    static final Set<String> COUNT_TOOLS =
        Set.of("count_participants", "cross_count", "authorized_count_participants", "authorized_cross_count", "authorized_study_counts");

    private final RestClient restClient;
    private final RestClient countClient;
    private final ObjectMapper objectMapper;
    private final String serviceToken;
    private volatile boolean initialized;

    /**
     * @param serviceToken the secret the gateway checks to admit this service to {@code /mcp} without the {@code PIC_SURE_MCP} privilege;
     *        it must equal the gateway's {@code AI_SERVICE_TOKEN}. Required only when the assistant is enabled, because a disabled
     *        assistant never calls the gateway
     * @param assistantEnabled {@code picsure.ai.enabled}; when false a blank {@code gatewayUrl} or {@code serviceToken} does not stop the
     *        service starting, because a disabled assistant never calls the gateway
     * @param readTimeout without one the HTTP client waits forever, hanging the chat turn
     * @param countReadTimeout the read timeout for {@link #COUNT_TOOLS} calls, longer than pic-sure-mcp's own wait for them so that a slow
     *        count ends with the MCP's message
     */
    public GatewayMcpToolGateway(
        @Value("${picsure.ai.mcp.gateway-url:}") String gatewayUrl, @Value("${picsure.ai.mcp.service-token:}") String serviceToken,
        @Value("${picsure.ai.enabled:false}") boolean assistantEnabled, ObjectMapper objectMapper,
        @Value("${picsure.ai.mcp.connect-timeout:5s}") Duration connectTimeout,
        @Value("${picsure.ai.mcp.read-timeout:20s}") Duration readTimeout,
        @Value("${picsure.ai.mcp.count-read-timeout:130s}") Duration countReadTimeout
    ) {
        boolean urlBlank = gatewayUrl == null || gatewayUrl.isBlank();
        boolean tokenBlank = serviceToken == null || serviceToken.isBlank();
        if (assistantEnabled && urlBlank) {
            throw new IllegalStateException("picsure.ai.mcp.gateway-url is required when picsure.ai.enabled=true and mcp.mode=gateway");
        }
        if (assistantEnabled && tokenBlank) {
            throw new IllegalStateException("picsure.ai.mcp.service-token is required when picsure.ai.enabled=true and mcp.mode=gateway");
        }
        this.serviceToken = tokenBlank ? "" : serviceToken.trim();
        String baseUrl = (urlBlank ? "" : gatewayUrl) + "/mcp";
        this.restClient = client(baseUrl, connectTimeout, readTimeout);
        this.countClient = client(baseUrl, connectTimeout, countReadTimeout);
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ToolDefinition> listTools(CallerContext caller) {
        ensureInitialized(caller);
        JsonNode response = post(restClient, rpcRequest(1, "tools/list", objectMapper.createObjectNode()), caller);
        // Thrown, not read as an empty list: with no tools the turn would still run, and the model would answer from memory.
        if (response == null || !response.path("result").path("tools").isArray()) {
            String message = response == null ? "empty response" : response.path("error").path("message").asText("no tool list");
            throw new IllegalStateException("MCP tools/list failed: " + message);
        }
        List<ToolDefinition> tools = new ArrayList<>();
        for (JsonNode tool : response.path("result").path("tools")) {
            tools.add(
                new ToolDefinition(tool.path("name").asText(), tool.path("description").asText(), tool.path("inputSchema").toString())
            );
        }
        return tools;
    }

    @Override
    public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("name", name);
        params.set("arguments", parseOrEmptyObject(argumentsJson));

        JsonNode response;
        try {
            // Inside the try: a failed handshake is the same outage to the model, and its raw message (URL, status) must not reach it.
            ensureInitialized(caller);
            response = post(COUNT_TOOLS.contains(name) ? countClient : restClient, rpcRequest(2, "tools/call", params), caller);
        } catch (RestClientException e) {
            log.warn("MCP tools/call failed: tool={} error={}", LogSanitizer.clean(name), LogSanitizer.clean(ErrorSummary.of(e)));
            log.debug("Failed MCP call, full error", e);
            return ToolResult.failure(COUNT_TOOLS.contains(name) ? COUNT_UNAVAILABLE : UNAVAILABLE);
        }
        if (response == null) {
            log.warn("MCP tools/call returned no body: tool={}", LogSanitizer.clean(name));
            return ToolResult.failure(UNAVAILABLE);
        }

        JsonNode error = response.path("error");
        if (!error.isMissingNode()) {
            return ToolResult.failure(error.path("message").asText("The dictionary/query service returned an error."));
        }

        JsonNode result = response.path("result");
        if (result.path("isError").asBoolean(false)) {
            return ToolResult.failure(result.path("content").path(0).path("text").asText("The tool call failed."));
        }
        // A tool that returns only text content (no structuredContent) still answers; reading just structuredContent would send "".
        JsonNode structured = result.path("structuredContent");
        return ToolResult.success(
            structured.isMissingNode() || structured.isNull() ? result.path("content").path(0).path("text").asText("")
                : structured.toString()
        );
    }

    /**
     * Sends {@code initialize} then {@code notifications/initialized} once; a no-op on every call after the first success. Concurrent first
     * calls wait for the one handshake rather than going ahead before it is done; a failed handshake is retried by the next call.
     */
    private void ensureInitialized(CallerContext caller) {
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            ObjectNode params = objectMapper.createObjectNode();
            params.put("protocolVersion", PROTOCOL_VERSION);
            params.set("capabilities", objectMapper.createObjectNode());
            ObjectNode clientInfo = objectMapper.createObjectNode();
            clientInfo.put("name", "pic-sure-ai-service");
            clientInfo.put("version", "1.0.0");
            params.set("clientInfo", clientInfo);
            JsonNode response = post(restClient, rpcRequest(0, "initialize", params), caller);
            JsonNode error = response == null ? null : response.path("error");
            if (error != null && !error.isMissingNode()) {
                throw new RestClientException("MCP initialize failed: " + error.path("message").asText("JSON-RPC error"));
            }

            ObjectNode notification = objectMapper.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", "notifications/initialized");
            post(restClient, notification, caller);
            initialized = true;
        }
    }

    private static RestClient client(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(connectTimeout);
        requestFactory.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    private JsonNode post(RestClient client, ObjectNode body, CallerContext caller) {
        try {
            return client.post().contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON, EVENT_STREAM)
                .headers(headers -> {
                    if (!serviceToken.isEmpty()) {
                        headers.set(SERVICE_TOKEN_HEADER, serviceToken);
                    }
                    if (caller != null) {
                        caller.applyTo(headers);
                        applyRequestId(headers, caller);
                        applySearchScope(headers, caller);
                    }
                }).body(body).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException.Unauthorized e) {
            // The model only ever sees "unavailable". A 401 is also what an expired user token gets, so name the credential only when the
            // gateway's body says it rejected the service credential.
            if (e.getResponseBodyAsString().contains("invalid_service_credential")) {
                log.error("The gateway rejected the AI service credential; check that AI_SERVICE_TOKEN matches the gateway's");
            }
            throw e;
        }
    }

    private static void applyRequestId(HttpHeaders headers, CallerContext caller) {
        if (caller.requestId() != null && !caller.requestId().isBlank()) {
            headers.set(RequestIdFilter.HEADER, caller.requestId());
        }
    }

    /** An open-access page (Discover) searches every study; every other page searches only the studies the researcher can access. */
    private static void applySearchScope(HttpHeaders headers, CallerContext caller) {
        if (GatewayUserResolver.ACCESS_TYPE_AUTHORIZED.equals(caller.accessType())) {
            headers.set(SEARCH_SCOPE_HEADER, CONSENTED_SCOPE);
        }
    }

    private ObjectNode rpcRequest(int id, String method, ObjectNode params) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        request.set("params", params);
        return request;
    }

    private JsonNode parseOrEmptyObject(String json) {
        try {
            return objectMapper.readTree(json == null || json.isBlank() ? "{}" : json);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }
}
