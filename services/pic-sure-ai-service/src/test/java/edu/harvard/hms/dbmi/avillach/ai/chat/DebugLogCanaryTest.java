package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import edu.harvard.hms.dbmi.avillach.ai.config.DebugLogging;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** With debug logging off, a value in any part of a turn reaches no log line, however low the log levels are set. */
class DebugLogCanaryTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CANARY = "CANARY-patient-value";
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final ChatRequest REQUEST = new ChatRequest("message " + CANARY, "conv-1", "req-1", null, null, null);
    private static final String SEARCH = "{\"search\":\"" + CANARY + "\"}";
    private static final String RUN = "{\"language\":\"python\",\"code\":\"print('" + CANARY + "')\"}";

    private RuntimeException toolFailure;
    private RuntimeException modelFailure;

    @Test
    void aTurnThatSearchesAndRunsFailingCodeLogsNoValueWithTheFlagOff() {
        List<ILoggingEvent> lines = linesAt(Level.TRACE, false, this::workbenchTurn);

        assertNoCanary(lines);
        assertTrue(lines.stream().anyMatch(e -> e.getFormattedMessage().startsWith("Chat turn: outcome=answered")), lines.toString());
    }

    @Test
    void theSameTurnDoesLogTheValueWithTheFlagOnSoTheCheckAboveCanFail() {
        List<ILoggingEvent> lines = linesAt(Level.TRACE, true, this::workbenchTurn);

        assertTrue(lines.stream().anyMatch(e -> text(e).contains(CANARY)));
    }

    @Test
    void aToolFailureThatQuotesTheRequestLogsNoValueWithTheFlagOff() {
        toolFailure = quotingHttpError();

        List<ILoggingEvent> lines = linesAt(Level.TRACE, false, this::workbenchTurn);

        assertNoCanary(lines);
        assertTrue(lines.stream().anyMatch(e -> e.getFormattedMessage().startsWith("Tool call failed:")), lines.toString());
    }

    @Test
    void aTurnThatWritesAReportLogsNoneOfItsTextOrResultsWithTheFlagOff() {
        String report =
            "{\"title\":\"" + CANARY + "\",\"sections\":[{\"section\":\"methods\",\"items\":[{\"markdown\":\"" + CANARY + "\"}]}]}";
        assertNoCanary(
            linesAt(
                Level.DEBUG, false,
                () -> loop(
                    call("read_results", "{\"cell_ids\":[\"" + CANARY + "\"]}"), call("save_report", report),
                    new ModelTurnResult(true, "ok", List.of(), 0, 0)
                ).handleWorkbench(REQUEST, CALLER)
            )
        );
    }

    @Test
    void aFailedTurnWhoseErrorQuotesTheRequestLogsNoValueWithTheFlagOff() {
        modelFailure = quotingHttpError();

        List<ILoggingEvent> lines = linesAt(Level.TRACE, false, this::failedTurn);

        assertNoCanary(lines);
        assertTrue(lines.stream().anyMatch(e -> e.getFormattedMessage().startsWith("Chat turn: outcome=error")), lines.toString());
    }

    @Test
    void aFailedTurnsFullErrorIsInTheDebugLinesWithTheFlagOn() {
        modelFailure = quotingHttpError();

        List<ILoggingEvent> lines = linesAt(Level.INFO, true, this::failedTurn);

        assertTrue(lines.stream().anyMatch(e -> e.getLevel() == Level.DEBUG && text(e).contains("400 Bad Request")), lines.toString());
    }

    @Test
    void theAssistantsLinesAtInfoAndAboveAreTheSameWithTheFlagOnOrOff() {
        List<String> off = infoLines(false);

        assertEquals(infoLines(true), off);
        assertEquals(
            List.of(
                "Model call: n=1 durationMs=N done=false toolCalls=[search_concepts] textChars=0 inputTokens=0 outputTokens=0",
                "Tool call: name=search_concepts id=t1 durationMs=N error=false chars=" + SEARCH.length()
            ), off.subList(0, 2)
        );
        assertTrue(off.getLast().startsWith("Chat turn: outcome=answered stop=none"), off.toString());
    }

    private List<String> infoLines(boolean debug) {
        return linesAt(
            Level.TRACE, debug,
            () -> loop(call("search_concepts", SEARCH), new ModelTurnResult(true, "reply", List.of(), 0, 0)).handle(REQUEST, CALLER)
        ).stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO)).map(ILoggingEvent::getFormattedMessage)
            .map(line -> line.replaceAll("durationMs=\\d+", "durationMs=N")).toList();
    }

    private void workbenchTurn() {
        loop(call("search_concepts", SEARCH), call("run_code", RUN), new ModelTurnResult(true, "reply " + CANARY, List.of(), 0, 0))
            .handleWorkbench(REQUEST, CALLER);
    }

    private void failedTurn() {
        ToolUseLoopService loop = loop(call("search_concepts", SEARCH));
        assertThrows(PicsureException.class, () -> loop.handle(REQUEST, CALLER));
    }

    private static ModelTurnResult call(String tool, String arguments) {
        return new ModelTurnResult(false, null, List.of(new RequestedToolCall("t1", tool, arguments)), 0, 0);
    }

    private static HttpClientErrorException quotingHttpError() {
        String message = "400 Bad Request: " + CANARY;
        return HttpClientErrorException
            .create(message, HttpStatus.BAD_REQUEST, "Bad Request", null, CANARY.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private ToolUseLoopService loop(ModelTurnResult... turns) {
        Deque<ModelTurnResult> left = new ArrayDeque<>(List.of(turns));
        McpToolGateway gateway = new McpToolGateway() {
            @Override
            public List<ToolDefinition> listTools(CallerContext caller) {
                return List.of(new ToolDefinition("search_concepts", "searches", "{}"));
            }

            @Override
            public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
                if (toolFailure != null) {
                    throw toolFailure;
                }
                return ToolResult.success(argumentsJson);
            }
        };
        AnalysisWorkbench workbench = mock(AnalysisWorkbench.class);
        when(workbench.run(anyString(), anyString(), anyString(), any(), anyInt())).thenReturn(
            new CellResult(
                "cell-1", new ModelView(JSON.createObjectNode().put("error", "ValueError: " + CANARY)), null, CellOutcome.ERRORED
            )
        );
        return new ToolUseLoopService((prompt, history, tools) -> {
            if (modelFailure != null) {
                throw modelFailure;
            }
            return left.size() > 1 ? left.poll() : left.peek();
        }, gateway, new ProposeQueryTool(JSON), 8, Set.of(), ToolUseLoopService.newConversationStore(),
            new WorkbenchTools(
                workbench, JSON, 5, Duration.ofSeconds(30), 3, new CellLogStore(Duration.ofHours(1), 10),
                new ReportTools(
                    mock(ViewSink.class),
                    new ReportOutputs(new ViewRenderer(ViewRenderer.Limits.defaults()), new ModelViewGate(ModelViewGate.Limits.defaults())),
                    JSON, true
                )
            )
        );
    }

    private static List<ILoggingEvent> linesAt(Level level, boolean debug, Runnable turn) {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level before = root.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        root.setLevel(level);
        try {
            new DebugLogging(debug);
            captured.list.clear();
            turn.run();
        } finally {
            root.getLoggerContext().resetTurboFilterList();
            root.getLoggerContext().getLogger("edu.harvard.hms.dbmi.avillach.ai").setLevel(null);
            root.setLevel(before);
            root.detachAppender(captured);
        }
        return List.copyOf(captured.list);
    }

    private static void assertNoCanary(List<ILoggingEvent> lines) {
        for (ILoggingEvent line : lines) {
            assertFalse(text(line).contains(CANARY), text(line));
        }
    }

    private static String text(ILoggingEvent event) {
        return event.getFormattedMessage()
            + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy()));
    }
}
