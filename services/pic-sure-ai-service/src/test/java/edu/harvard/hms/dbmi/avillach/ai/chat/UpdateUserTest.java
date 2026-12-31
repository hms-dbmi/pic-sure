package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code update_user}: a message to the researcher before the turn ends, and the extra model calls it buys. */
class UpdateUserTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final ChatRequest REQUEST = new ChatRequest("analyse", "conv-1", "req-1", null, null, null);
    private static final int LIMIT = 8;

    private final AnalysisWorkbench workbench = mock(AnalysisWorkbench.class);
    private final TurnProgress progress = new TurnProgress();
    private final List<List<ConversationEntry>> histories = new ArrayList<>();
    /** What the browser would have been shown when each model call was made. */
    private final List<List<TurnUpdate>> shownAtCall = new ArrayList<>();
    private List<String> toolNames = List.of();

    /** @param model the model's answer to its n-th call, counted from 1 */
    private ChatResponse run(int maxRuns, IntFunction<ModelTurnResult> model) {
        ConverseModelClient client = new ConverseModelClient() {
            @Override
            public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
                histories.add(List.copyOf(history));
                shownAtCall.add(progress.snapshot().updates());
                toolNames = tools.stream().map(ToolDefinition::name).toList();
                return model.apply(histories.size());
            }
        };
        McpToolGateway gateway = mock(McpToolGateway.class);
        when(gateway.listTools(any())).thenReturn(List.of());
        when(gateway.callTool(any(), any(), any())).thenReturn(ToolResult.success("{}"));
        WorkbenchTools tools = new WorkbenchTools(workbench, JSON, maxRuns, Duration.ofSeconds(30), 2);
        ToolUseLoopService loop = new ToolUseLoopService(
            client, gateway, new ProposeQueryTool(JSON), LIMIT, Set.of(), ToolUseLoopService.newConversationStore(), tools
        );
        return loop.handleWorkbench(REQUEST, CALLER, progress);
    }

    private static ModelTurnResult calls(RequestedToolCall... calls) {
        return new ModelTurnResult(false, null, List.of(calls), 1, 1);
    }

    private static ModelTurnResult done(String text) {
        return new ModelTurnResult(true, text, List.of(), 1, 1);
    }

    private static RequestedToolCall update(String message) {
        return new RequestedToolCall("call-u", "update_user", JSON.createObjectNode().put("message", message).toString());
    }

    /** A call that always works and buys nothing. */
    private static RequestedToolCall lookup() {
        return new RequestedToolCall("call-l", "get_concept", "{}");
    }

    private static List<String> texts(List<TurnUpdate> updates) {
        return updates.stream().map(TurnUpdate::text).toList();
    }

    /** The results the model was given for its update_user calls, as its last call saw them. */
    private List<ToolResultEntry> updateResults() {
        return histories.getLast().stream().filter(ToolResultEntry.class::isInstance).map(ToolResultEntry.class::cast)
            .filter(result -> result.toolName().equals("update_user")).toList();
    }

    @Test
    void anUpdateIsInTheProgressBeforeTheTurnEnds() {
        run(5, call -> call == 1 ? calls(update("Loading the cohort.")) : done("Done."));

        assertEquals(List.of(), shownAtCall.get(0));
        assertEquals(List.of("Loading the cohort."), texts(shownAtCall.get(1)));
        assertFalse(updateResults().getFirst().error());
        assertTrue(toolNames.contains("update_user"));
    }

    @Test
    void theReplyCarriesTheUpdatesInOrder() {
        ChatResponse response =
            run(5, call -> call == 1 ? calls(update("First."), update("Second.")) : call == 2 ? calls(update("Third.")) : done("Done."));

        assertEquals(List.of("First.", "Second.", "Third."), texts(response.updates()));
        assertEquals("Done.", response.response());
    }

    @Test
    void aTurnWithNoUpdateLeavesThemOutOfTheReply() {
        ChatResponse response = run(5, call -> done("Done."));

        assertNull(response.updates());
        assertFalse(JSON.valueToTree(response).has("updates"));
    }

    @Test
    void theFirstTwoUpdatesGiveFreshRoundsAndTheThirdDoesNot() {
        // An update on the 7th call of each allowance, the latest that still leaves a call after it.
        run(5, call -> call % 7 == 0 ? calls(update("Update " + call)) : calls(lookup()));

        // 7, then 7 more, then a full allowance the third update (call 21) does not extend, then the closing call.
        assertEquals(7 + 7 + LIMIT + 1, histories.size());
        assertTrue(histories.size() <= 3 * LIMIT + 1);
    }

    @Test
    void twoUpdatesInOneRoundGiveOneFreshAllowance() {
        run(5, call -> call == 1 ? calls(update("One."), update("Two.")) : call == 2 ? calls(update("Three.")) : calls(lookup()));

        assertEquals(1 + LIMIT + 1, histories.size());
    }

    @Test
    void withoutUpdatesTheLimitIsWhatItWas() {
        run(5, call -> calls(lookup()));

        assertEquals(LIMIT + 1, histories.size());
    }

    @Test
    void aSixthUpdateIsAToolError() {
        ChatResponse response = run(5, call -> call <= 6 ? calls(update("Update " + call)) : done("Done."));

        assertEquals(5, response.updates().size());
        assertEquals(List.of(false, false, false, false, false, true), updateResults().stream().map(ToolResultEntry::error).toList());
        assertEquals(5, progress.snapshot().updates().size());
    }

    @Test
    void aBlankOrOverlongMessageIsAToolErrorAndDoesNotCount() {
        List<String> refused = List
            .of("{\"message\":\"  \"}", "{\"message\":5}", "not json", JSON.createObjectNode().put("message", "x".repeat(4001)).toString());

        ChatResponse response = run(5, call -> {
            if (call <= refused.size()) {
                return calls(new RequestedToolCall("call-u", "update_user", refused.get(call - 1)));
            }
            return call == refused.size() + 1 ? calls(update("x".repeat(4000))) : done("Done.");
        });

        assertEquals(List.of(true, true, true, true, false), updateResults().stream().map(ToolResultEntry::error).toList());
        assertEquals(1, response.updates().size());
    }

    @Test
    void aRefusedUpdateGivesNoFreshRounds() {
        run(5, call -> call == 7 ? calls(new RequestedToolCall("call-u", "update_user", "{\"message\":\"\"}")) : calls(lookup()));

        assertEquals(LIMIT + 1, histories.size());
    }

    @Test
    void anUpdateDoesNotResetTheRunLimit() {
        JsonNode view = JsonNodeFactory.instance.objectNode().put("stdout", "1");
        when(workbench.run(any(), any(), any(), any(), anyInt()))
            .thenReturn(new CellResult("cell-1", new ModelView(view), "view-1", CellOutcome.SUCCEEDED));
        RequestedToolCall code = new RequestedToolCall("call-r", "run_code", "{\"language\":\"python\",\"code\":\"1\"}");

        run(2, call -> call == 3 ? calls(update("Still working.")) : call <= 5 ? calls(code) : done("Done."));

        verify(workbench, times(2)).run(any(), any(), any(), any(), anyInt());
    }

    @Test
    void thePlainChatIsNotOfferedIt() {
        McpToolGateway gateway = mock(McpToolGateway.class);
        when(gateway.listTools(any())).thenReturn(List.of());
        ConverseModelClient client = (prompt, history, tools) -> {
            toolNames = tools.stream().map(ToolDefinition::name).toList();
            histories.add(List.copyOf(history));
            return histories.size() == 1 ? calls(update("Hello.")) : done("Done.");
        };
        WorkbenchTools tools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 2);

        ChatResponse response = new ToolUseLoopService(
            client, gateway, new ProposeQueryTool(JSON), LIMIT, Set.of(), ToolUseLoopService.newConversationStore(), tools
        ).handle(REQUEST, CALLER);

        assertFalse(toolNames.contains("update_user"));
        assertTrue(updateResults().getFirst().error());
        assertNull(response.updates());
    }
}
