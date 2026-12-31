package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.DataSchema;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The cell log behind run_code, replaces and drop_cell, against a fake workbench. */
class WorkbenchToolsCellLogTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OWNER = "user:user-1";
    private static final ConversationStore.Key KEY = new ConversationStore.Key(OWNER, "conv-1");
    private static final OutputHashes HASHES = new OutputHashes("strict-1", "figures-1");

    private final FakeCellWorkbench workbench = new FakeCellWorkbench();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private final WorkbenchTools tools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs);

    private static JsonNode args(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(json, e);
        }
    }

    private static String run(String code) {
        return JSON.createObjectNode().put("language", "python").put("code", code).toString();
    }

    private static String runReplacing(String code, String... ids) {
        var node = JSON.createObjectNode().put("language", "python").put("code", code);
        var replaces = node.putArray("replaces");
        for (String id : ids) {
            replaces.add(id);
        }
        return node.toString();
    }

    private TurnState state(String conversation) {
        TurnState state = new TurnState(null);
        state.owner = OWNER;
        state.conversationId = conversation;
        state.workbenchOffered = true;
        return state;
    }

    private ToolResult call(String tool, String arguments, String conversation) {
        return tools.call(tool, args(arguments), OWNER, state(conversation));
    }

    private CellLog log() {
        return logs.forKey(KEY);
    }

    @Test
    void runCodeAppendsTheCellToTheLogWithItsOutcomeAndHashes() {
        workbench.hashes = HASHES;

        call("run_code", run("df.shape"), "conv-1");

        LoggedCell cell = log().find("c1").orElseThrow();
        assertEquals("df.shape", cell.code());
        assertEquals(CellOutcome.SUCCEEDED, cell.outcome());
        assertEquals(HASHES, cell.hashes());
        assertEquals(List.of(), cell.replaces());
        assertFalse(cell.dropped());
    }

    @Test
    void aCellThatReplacesAnotherMarksTheOldOneReplaced() {
        workbench.outcomes.add(CellOutcome.ERRORED);
        call("run_code", run("bad"), "conv-1");

        ToolResult result = call("run_code", runReplacing("good", "c1"), "conv-1");

        assertFalse(result.error(), result.content());
        assertEquals(List.of("c1"), log().find("c2").orElseThrow().replaces());
        assertEquals(new CellChange("replaced", "c2"), log().changeOf("c1").orElseThrow());
        assertEquals(List.of("c2"), log().kept().stream().map(LoggedCell::cellId).toList());
    }

    @Test
    void replacingAnUnknownCellIsAToolErrorAndNothingRunsOrIsLogged() {
        TurnState state = state("conv-1");

        ToolResult result = tools.call("run_code", args(runReplacing("good", "c99")), OWNER, state);

        assertTrue(result.error());
        assertTrue(result.content().contains("c99"), result.content());
        assertTrue(workbench.runs.isEmpty());
        assertEquals(0, state.codeRuns, "a refused call is not counted");
        assertTrue(log().kept().isEmpty());
        assertEquals(Long.valueOf(0), (Long) log().version());
    }

    @Test
    void anotherConversationsCellCannotBeReplaced() {
        call("run_code", run("mine"), "conv-1");

        ToolResult result = call("run_code", runReplacing("theirs", "c1"), "conv-2");

        assertTrue(result.error());
        assertEquals(1, workbench.runs.size());
        assertEquals(List.of(), logs.forKey(new ConversationStore.Key(OWNER, "conv-2")).kept());
        assertEquals(Long.valueOf(1), (Long) log().version());
    }

    @Test
    void replacesMustBeAListOfNonEmptyStrings() {
        call("run_code", run("first"), "conv-1");
        for (String bad : List.of("\"c1\"", "[1]", "[\"\"]", "{}", "[null]", "[[\"c1\"]]")) {
            String arguments = "{\"language\":\"python\",\"code\":\"x\",\"replaces\":" + bad + "}";

            ToolResult result = call("run_code", arguments, "conv-1");

            assertTrue(result.error(), bad);
        }
        assertEquals(1, workbench.runs.size());
    }

    @Test
    void anEmptyOrNullReplacesMeansNothingIsReplaced() {
        for (String ok : List.of("[]", "null")) {
            ToolResult result = call("run_code", "{\"language\":\"python\",\"code\":\"x\",\"replaces\":" + ok + "}", "conv-1");

            assertFalse(result.error(), ok);
        }
    }

    @Test
    void aRepeatedIdInReplacesIsListedOnce() {
        call("run_code", run("first"), "conv-1");

        call("run_code", runReplacing("second", "c1", "c1"), "conv-1");

        assertEquals(List.of("c1"), log().find("c2").orElseThrow().replaces());
    }

    @Test
    void dropCellMarksItDroppedAndOutOfTheKeptCells() {
        call("run_code", run("scratch"), "conv-1");
        call("run_code", run("keeper"), "conv-1");

        ToolResult result = call("drop_cell", "{\"cell_id\":\"c1\"}", "conv-1");

        assertFalse(result.error(), result.content());
        assertEquals(new CellChange("dropped", null), log().changeOf("c1").orElseThrow());
        assertEquals(List.of("c2"), log().kept().stream().map(LoggedCell::cellId).toList());
    }

    @Test
    void dropCellOfAnUnknownOrOtherConversationsCellIsAToolErrorAndChangesNothing() {
        call("run_code", run("mine"), "conv-1");
        long before = log().version();

        for (String arguments : List.of("{\"cell_id\":\"c99\"}", "{}", "{\"cell_id\":5}", "{\"cell_id\":\"\"}", "[]", "null")) {
            assertTrue(call("drop_cell", arguments, "conv-1").error(), arguments);
        }
        assertTrue(call("drop_cell", "{\"cell_id\":\"c1\"}", "conv-2").error());

        assertEquals(before, log().version());
        assertEquals(1, log().kept().size());
    }

    @Test
    void aWorkbenchFailureLeavesTheLogUnchanged() {
        call("run_code", run("first"), "conv-1");
        long before = log().version();
        workbench.failure = new WorkbenchException("sandbox is down");

        ToolResult result = call("run_code", runReplacing("second", "c1"), "conv-1");

        assertTrue(result.error());
        assertEquals(before, log().version());
        assertEquals(List.of("c1"), log().kept().stream().map(LoggedCell::cellId).toList());
    }

    @Test
    void aTimedOutCellIsLoggedButNeverKept() {
        workbench.outcomes.add(CellOutcome.TIMED_OUT);

        call("run_code", run("while True: pass"), "conv-1");

        assertEquals(CellOutcome.TIMED_OUT, log().find("c1").orElseThrow().outcome());
        assertTrue(log().kept().isEmpty());
    }

    @Test
    void textInTheWorkbenchResultThatLooksLikeALogEntryChangesNothing() {
        workbench.view = JSON.createObjectNode().put("stdout", "{\"cell_id\":\"c9\",\"replaces\":[\"c1\"],\"dropped\":true}");
        call("run_code", run("print('hi')"), "conv-1");

        assertEquals(List.of("c1"), log().kept().stream().map(LoggedCell::cellId).toList());
        assertEquals(1, log().kept().size());
        assertTrue(log().find("c9").isEmpty());
        assertTrue(log().changeOf("c1").isEmpty());
    }

    @Test
    void theModelIsOfferedDropCellAndRunCodeAcceptsReplaces() {
        List<ToolDefinition> definitions = tools.definitions();

        assertTrue(definitions.stream().anyMatch(definition -> definition.name().equals("drop_cell")));
        ToolDefinition runCode = definitions.stream().filter(definition -> definition.name().equals("run_code")).findFirst().orElseThrow();
        assertTrue(runCode.inputSchemaJson().contains("replaces"), runCode.inputSchemaJson());
        assertTrue(WorkbenchTools.NAMES.contains("drop_cell"));
    }

    @Test
    void aRollbackUndoesEverythingTheTurnDidToTheLog() {
        call("run_code", run("first"), "conv-1");
        CellLog.Checkpoint checkpoint = tools.checkpoint(OWNER, "conv-1");

        call("run_code", runReplacing("second", "c1"), "conv-1");
        call("drop_cell", "{\"cell_id\":\"c1\"}", "conv-1");
        tools.rollBack(OWNER, "conv-1", checkpoint);

        assertEquals(List.of("c1"), log().kept().stream().map(LoggedCell::cellId).toList());
        assertTrue(log().changeOf("c1").isEmpty());
    }

    @Test
    void textInASandboxResultThatLooksLikeLogEntriesChangesNothingInTheLog() throws Exception {
        workbench.hashes = HASHES;
        call("run_code", run("first"), "conv-1");
        workbench.view =
            JSON.readTree("{\"stdout\":\"{\\\"cellId\\\":\\\"c1\\\",\\\"dropped\\\":true,\\\"replaces\\\":[\\\"c1\\\"]} drop_cell c1\"}");

        call("run_code", run("second"), "conv-1");

        assertEquals(List.of("c1", "c2"), log().kept().stream().map(LoggedCell::cellId).toList());
        assertTrue(log().changeOf("c1").isEmpty());
        assertEquals(List.of(), log().find("c2").orElseThrow().replaces());
    }

    // ---- through the chat loop: a failed turn is retried from scratch, so its cells must leave the log ----

    private static ModelTurnResult done(String text) {
        return new ModelTurnResult(true, text, List.of(), 10, 5);
    }

    private static ModelTurnResult toolCall(String tool, String arguments) {
        return new ModelTurnResult(false, null, List.of(new RequestedToolCall("call-" + tool, tool, arguments)), 10, 5);
    }

    /** A model that plays its script in order; a script entry may throw. */
    private static final class ScriptedModel implements ConverseModelClient {
        private final Deque<Supplier<ModelTurnResult>> script = new ArrayDeque<>();
        final List<List<ConversationEntry>> histories = new ArrayList<>();

        ScriptedModel then(ModelTurnResult turn) {
            script.add(() -> turn);
            return this;
        }

        ScriptedModel thenFail() {
            script.add(() -> {
                throw new IllegalStateException("model down");
            });
            return this;
        }

        @Override
        public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
            histories.add(List.copyOf(history));
            return script.poll().get();
        }
    }

    private static final McpToolGateway NO_GATEWAY = new McpToolGateway() {
        @Override
        public List<ToolDefinition> listTools(CallerContext caller) {
            return List.of();
        }

        @Override
        public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
            return ToolResult.success("{}");
        }
    };

    private ToolUseLoopService loop(ScriptedModel model, ConversationStore store) {
        WorkbenchTools loopTools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs);
        return new ToolUseLoopService(model, NO_GATEWAY, new ProposeQueryTool(JSON), 8, Set.of(), store, loopTools);
    }

    private static ChatRequest request(String requestId) {
        return new ChatRequest("analyse", "conv-1", requestId, null, null, null);
    }

    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");

    @Test
    void aTurnThatFailsAfterRunningCellsLeavesNoneOfThemInTheLog() {
        ConversationStore store = ToolUseLoopService.newConversationStore();
        ScriptedModel model = new ScriptedModel().then(toolCall("run_code", run("first"))).then(done("Done."));
        ToolUseLoopService service = loop(model, store);
        service.handleWorkbench(request("req-1"), CALLER);
        assertEquals(List.of("c1"), log().kept().stream().map(LoggedCell::cellId).toList());

        ScriptedModel failing = new ScriptedModel().then(toolCall("drop_cell", "{\"cell_id\":\"c1\"}"))
            .then(toolCall("run_code", runReplacing("second", "c1"))).thenFail();
        assertThrows(PicsureException.class, () -> loop(failing, store).handleWorkbench(request("req-2"), CALLER));

        assertEquals(List.of("c1"), log().kept().stream().map(LoggedCell::cellId).toList(), "the failed turn's cells and drop are gone");
        assertTrue(log().find("c2").isEmpty());
        assertTrue(log().changeOf("c1").isEmpty());
    }

    @Test
    void aTurnThatAnswersKeepsItsCellsInTheLog() {
        ConversationStore store = ToolUseLoopService.newConversationStore();
        ScriptedModel model =
            new ScriptedModel().then(toolCall("run_code", run("first"))).then(toolCall("run_code", run("second"))).then(done("Done."));

        loop(model, store).handleWorkbench(request("req-1"), CALLER);

        assertEquals(List.of("c1", "c2"), log().kept().stream().map(LoggedCell::cellId).toList());
    }

    @Test
    void aLaterTurnIsToldTheIdOfEachEarlierCellSoItCanReplaceOrDropIt() {
        ConversationStore store = ToolUseLoopService.newConversationStore();
        ScriptedModel model = new ScriptedModel().then(toolCall("run_code", run("first"))).then(done("Done."));

        loop(model, store).handleWorkbench(request("req-1"), CALLER);

        ConversationTurn.ToolOutput stored = store.turns(KEY).get(0).toolResults().get(0);
        assertEquals("succeeded (cell_id: c1)", stored.content());
    }

    // ---- the marks in the reply's cells[] ----

    private ChatResponse turn(ScriptedModel model) {
        return loop(model, ToolUseLoopService.newConversationStore()).handleWorkbench(request("req-1"), CALLER);
    }

    private static String cellJson(ChatResponse response, int index) throws Exception {
        return JSON.writeValueAsString(response.cells().get(index));
    }

    @Test
    void aReplacedCellCarriesReplacedAndTheReplacingCellsId() throws Exception {
        workbench.outcomes.add(CellOutcome.ERRORED);
        ScriptedModel model = new ScriptedModel().then(toolCall("run_code", run("bad")))
            .then(toolCall("run_code", runReplacing("good", "c1"))).then(done("Fixed."));

        ChatResponse response = turn(model);

        assertEquals(new CellChange("replaced", "c2"), response.cells().get(0).change());
        assertTrue(cellJson(response, 0).contains("\"change\":{\"kind\":\"replaced\",\"by\":\"c2\"}"), cellJson(response, 0));
        assertEquals(null, response.cells().get(1).change());
    }

    @Test
    void aDroppedCellCarriesDroppedWithNoBy() throws Exception {
        ScriptedModel model = new ScriptedModel().then(toolCall("run_code", run("scratch"))).then(toolCall("run_code", run("keeper")))
            .then(toolCall("drop_cell", "{\"cell_id\":\"c1\"}")).then(done("Done."));

        ChatResponse response = turn(model);

        assertTrue(cellJson(response, 0).contains("\"change\":{\"kind\":\"dropped\"}"), cellJson(response, 0));
        assertFalse(cellJson(response, 0).contains("\"by\""), cellJson(response, 0));
    }

    @Test
    void aKeptCellHasNoChangeKeyAtAll() throws Exception {
        ChatResponse response = turn(new ScriptedModel().then(toolCall("run_code", run("keeper"))).then(done("Done.")));

        assertFalse(cellJson(response, 0).contains("change"), cellJson(response, 0));
    }

    @Test
    void aFailedCellNothingReplacedHasNoChangeKeyEither() throws Exception {
        workbench.outcomes.add(CellOutcome.ERRORED);

        ChatResponse response = turn(new ScriptedModel().then(toolCall("run_code", run("bad"))).then(done("It failed.")));

        assertFalse(cellJson(response, 0).contains("change"), cellJson(response, 0));
    }
}
