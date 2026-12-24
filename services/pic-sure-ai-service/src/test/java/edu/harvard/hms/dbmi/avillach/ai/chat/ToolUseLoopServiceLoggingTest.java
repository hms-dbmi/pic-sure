package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text the caller or the model controls must not add lines, or any other control character, to this service's log. */
class ToolUseLoopServiceLoggingTest {

    private static final String FORGED = "\r\nERROR forged line\u001b[31m";
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1" + FORGED);

    private final Logger logger = (Logger) LoggerFactory.getLogger(ToolUseLoopService.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private Level originalLevel;

    @BeforeEach
    void captureEveryLevel() {
        originalLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void restoreTheLogger() {
        logger.detachAppender(logged);
        logger.setLevel(originalLevel);
    }

    @Test
    void aToolCallWithLineBreaksInItsNameIdAndResultIsLoggedOnOneLine() {
        runTurn(new RequestedToolCall("id" + FORGED, "search" + FORGED, "{}"), ToolResult.success("found" + FORGED), null);

        assertLoggedOnOneLine("Tool call: name=search id=id__ERROR forged line_[31m");
        assertLoggedOnOneLine("Chat turn: outcome=answered");
    }

    @Test
    void aFailedToolCallIsLoggedOnOneLine() {
        runTurn(new RequestedToolCall("id" + FORGED, "search" + FORGED, "{}"), null, new IllegalStateException("down" + FORGED));

        assertLoggedOnOneLine("Tool call failed: name=search id=id__ERROR forged line_[31m");
    }

    @Test
    void aFailedFacetLookupIsLoggedOnOneLine() {
        String proposal = "{\"search\":\"age\",\"facets\":[{\"category\":\"study\",\"name\":\"nhanes\"}]}";

        runTurn(new RequestedToolCall("id", ProposeQueryTool.NAME, proposal), null, new IllegalStateException("down" + FORGED));

        assertLoggedOnOneLine("Facet lookup failed");
    }

    /** One turn: the model asks for the call, the gateway answers or throws, and the model finishes. */
    private static void runTurn(RequestedToolCall call, ToolResult result, RuntimeException failure) {
        Deque<ModelTurnResult> turns = new ArrayDeque<>(
            List.of(new ModelTurnResult(false, null, List.of(call), 10, 5), new ModelTurnResult(true, "Done" + FORGED, List.of(), 10, 5))
        );
        McpToolGateway gateway = new McpToolGateway() {
            @Override
            public List<ToolDefinition> listTools(CallerContext caller) {
                return List.of();
            }

            @Override
            public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
                if (failure != null) {
                    throw failure;
                }
                return result;
            }
        };
        ChatRequest request = new ChatRequest("hi" + FORGED, "conv-1", "req-1", null, null, null);
        new ToolUseLoopService(
            (systemPrompt, history, tools) -> turns.size() > 1 ? turns.poll() : turns.peek(), gateway,
            new ProposeQueryTool(new ObjectMapper()), 8
        ).handle(request, CALLER);
    }

    private void assertLoggedOnOneLine(String start) {
        List<String> messages = logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertEquals(1, messages.stream().filter(message -> message.startsWith(start)).count(), messages.toString());
        assertTrue(
            messages.stream().noneMatch(message -> message.chars().anyMatch(Character::isISOControl)),
            () -> "a log message holds a control character: " + messages
        );
    }
}
