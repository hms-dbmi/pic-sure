package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CloseReason;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.DataSchema;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The code-execution tools in the chat loop, against a fake workbench. */
class WorkbenchToolsLoopTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ChatRequest REQUEST = new ChatRequest("analyse", "conv-1", "req-1", null, null, null);
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final String OWNER = CALLER.owner();
    private static final String RUN = "{\"language\":\"python\",\"code\":\"print(df.age.mean())\"}";
    private static final String CANARY = "CANARY-full-view-row";

    @Test
    void theToolsAreOfferedOnTheWorkbenchEndpointOnly() {
        Harness plain = new Harness(5, doneTurn("ok"));
        plain.loop.handle(REQUEST, CALLER);
        assertFalse(plain.model.lastToolNames.contains("run_code"), plain.model.lastToolNames.toString());
        assertFalse(plain.model.lastToolNames.contains("describe_data"), plain.model.lastToolNames.toString());
        assertFalse(plain.model.lastSystemPrompt.contains("run_code"));

        Harness workbench = new Harness(5, doneTurn("ok"));
        workbench.loop.handleWorkbench(REQUEST, CALLER);
        assertTrue(workbench.model.lastToolNames.containsAll(List.of("run_code", "describe_data", "propose_query")));
        assertTrue(workbench.model.lastSystemPrompt.contains("run_code"));
        assertFalse(workbench.model.lastToolNames.contains("save_report"), "reports are off unless switched on");
        assertFalse(workbench.model.lastToolNames.contains("read_results"));
        assertFalse(workbench.model.lastSystemPrompt.contains("save_report"));
    }

    @Test
    void aModelThatCallsRunCodeOnThePlainEndpointAnywayIsRefusedAndNothingRuns() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));

        harness.loop.handle(REQUEST, CALLER);

        assertTrue(harness.workbench.runs.isEmpty());
        assertTrue(lastToolResult(harness.model).content().startsWith("Unknown tool"));
    }

    @Test
    void runCodeCallsTheWorkbenchOnceAndTheModelGetsTheGatedResultInTheEnvelope() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("The mean age is 54."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(1, harness.workbench.runs.size());
        assertEquals("print(df.age.mean())", harness.workbench.runs.get(0));
        assertEquals(Duration.ofSeconds(30), harness.workbench.lastTimeout);
        assertEquals(OWNER, harness.workbench.lastOwner);
        JsonNode result = parse(lastToolResult(harness.model));
        assertFalse(lastToolResult(harness.model).error());
        assertEquals("cell-1", result.path("cell_id").asText());
        assertEquals("mean 54", result.path("untrusted_sandbox_output").path("stdout").asText());
        assertEquals("The mean age is 54.", response.response());
    }

    @Test
    void theNewToolsAreDispatchedWithoutTheGatewayToolClass() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), toolCallTurn("describe_data", "{}"), doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.gateway.calls.isEmpty(), harness.gateway.calls.toString());
    }

    @Test
    void aBadLanguageOrEmptyCodeIsAToolErrorAndNeverReachesTheWorkbench() {
        for (
            String arguments : List.of(
                "{\"language\":\"r\",\"code\":\"x\"}", "{\"code\":\"x\"}", "{\"language\":\"python\",\"code\":\"\"}",
                "{\"language\":\"python\",\"code\":\"  \"}", "{\"language\":\"python\"}", "{\"language\":\"python\",\"code\":5}",
                "not json", "null", "[]", "\"print(1)\""
            )
        ) {
            Harness harness = new Harness(5, toolCallTurn("run_code", arguments), doneTurn("ok"));

            ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

            assertTrue(harness.workbench.runs.isEmpty(), arguments);
            assertTrue(lastToolResult(harness.model).error(), arguments);
            assertEquals("ok", response.response());
        }
    }

    @Test
    void codeThatShowsRowsIsRefusedWithoutUsingARunAndTheModelCanCorrectIt() {
        Harness harness = new Harness(
            1, toolCallTurn("run_code", "{\"language\":\"python\",\"code\":\"print(df.head())\"}"), toolCallTurn("run_code", RUN),
            doneTurn("ok")
        );

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(List.of("print(df.age.mean())"), harness.workbench.runs);
        assertTrue(harness.model.histories.toString().contains(WorkbenchTools.ROWS_REFUSED_RESULT));
    }

    @Test
    void unparseableArgumentsAreReportedAsInvalidJsonNotAsAWrongLanguage() {
        Harness harness = new Harness(5, toolCallTurn("run_code", "{\"language\":\"python\",\"code\":\"print(\"x\")\"}"), doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(lastToolResult(harness.model).content().contains("not valid JSON"), lastToolResult(harness.model).content());
        assertTrue(harness.workbench.runs.isEmpty());
    }

    @Test
    void anOpenAccessPageIsRefusedAndNothingIsOfferedOrRun() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
        ChatRequest open = new ChatRequest("analyse", "conv-1", "req-1", null, null, null, true);

        PicsureException refused = assertThrows(PicsureException.class, () -> harness.loop.handleWorkbench(open, CALLER));

        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
        assertTrue(harness.workbench.runs.isEmpty());
        assertTrue(harness.model.lastToolNames.isEmpty());
    }

    @Test
    void modelWrittenCodeThatLooksLikeAConceptPathIsNotRefusedByThePathGuard() {
        String code = "{\"language\":\"python\",\"code\":\"df['\\\\\\\\phs000001\\\\\\\\age\\\\\\\\']\"}";
        Harness harness = new Harness(5, toolCallTurn("run_code", code), doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(1, harness.workbench.runs.size());
    }

    @Test
    void describeDataGivesTheModelColumnNamesAndTypes() {
        Harness harness = new Harness(5, toolCallTurn("describe_data", "{}"), doneTurn("ok"));
        harness.workbench.schema = new DataSchema(List.of(new DataSchema.Column("age", "int64"), new DataSchema.Column("sex", "object")));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        JsonNode columns = parse(lastToolResult(harness.model)).path("untrusted_sandbox_output").path("columns");
        assertEquals("age", columns.get(0).path("name").asText());
        assertEquals("int64", columns.get(0).path("type").asText());
        assertEquals("sex", columns.get(1).path("name").asText());
    }

    @Test
    void describeDataMarksOnlyTheColumnsWhoseCellsHoldSeveralValues() {
        Harness harness = new Harness(5, toolCallTurn("describe_data", "{}"), doneTurn("ok"));
        harness.workbench.schema =
            new DataSchema(List.of(new DataSchema.Column("age", "int64"), new DataSchema.Column("total_ige", "object", true)));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        JsonNode columns = parse(lastToolResult(harness.model)).path("untrusted_sandbox_output").path("columns");
        assertTrue(columns.get(0).path("multiple_values").isMissingNode(), columns.toString());
        assertTrue(columns.get(1).path("multiple_values").asBoolean(), columns.toString());
    }

    @Test
    void theSchemaTypeHasNoFieldThatCanHoldACellValue() {
        assertEquals(List.of("columns"), Stream.of(DataSchema.class.getRecordComponents()).map(c -> c.getName()).toList());
        assertEquals(
            List.of("name String", "type String", "multipleValues boolean"),
            Stream.of(DataSchema.Column.class.getRecordComponents()).map(c -> c.getName() + " " + c.getType().getSimpleName()).toList()
        );
    }

    @Test
    void theExtraRunCodeCallGetsALimitErrorAndTheTurnFinishes() {
        Harness harness = new Harness(
            2, toolCallTurn("run_code", RUN), toolCallTurn("run_code", RUN), toolCallTurn("run_code", RUN), doneTurn("Here is what I have.")
        );

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(2, harness.workbench.runs.size(), "the third call never reaches the workbench");
        assertTrue(lastToolResult(harness.model, 4).error());
        assertTrue(lastToolResult(harness.model, 4).content().contains("limit"), lastToolResult(harness.model, 4).content());
        assertEquals("Here is what I have.", response.response());
        assertEquals(Boolean.TRUE, response.unfinished(), "a run was refused, so there is more to carry on with");
    }

    @Test
    void usingEveryAllowedRunWithoutWantingAnotherIsAFinishedReply() {
        Harness harness = new Harness(2, toolCallTurn("run_code", RUN), toolCallTurn("run_code", RUN), doneTurn("All done."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(2, harness.workbench.runs.size());
        assertNull(response.unfinished());
    }

    @Test
    void codeSentTogetherWithACellThatFailedIsNotRunOnTheEarlierData() {
        for (CellOutcome outcome : List.of(CellOutcome.ERRORED, CellOutcome.TIMED_OUT)) {
            Harness harness = new Harness(5, runCodeTurn(5), toolCallTurn("run_code", RUN), doneTurn("ok"));
            harness.workbench.nextOutcome = outcome;

            harness.loop.handleWorkbench(REQUEST, CALLER);

            assertEquals(2, harness.workbench.runs.size(), "the failed cell, then the one sent after reading its result");
            assertEquals(
                4,
                Collections.frequency(
                    harness.model.histories.get(1).stream().filter(ToolResultEntry.class::isInstance)
                        .map(entry -> ((ToolResultEntry) entry).content()).toList(),
                    ToolUseLoopService.EARLIER_STEP_FAILED_RESULT
                )
            );
        }
    }

    @Test
    void codeSentTogetherWithALoadThatFailedIsNotRunOnTheEarlierData() {
        ModelTurnResult loadAndRun = new ModelTurnResult(
            false, null, List.of(new RequestedToolCall("load", "load_cohort", "{}"), new RequestedToolCall("run", "run_code", RUN)), 10, 5
        );
        Harness harness = new Harness(5, loadAndRun, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.workbench.runs.isEmpty());
        assertEquals(ToolUseLoopService.EARLIER_STEP_FAILED_RESULT, lastToolResult(harness.model).content());
    }

    @Test
    void codeSentTogetherAllRunsWhenEachCellSucceeds() {
        Harness harness = new Harness(5, runCodeTurn(3), doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(3, harness.workbench.runs.size());
    }

    @Test
    void aTimeoutResultReachesTheModelAndTheTurnContinues() {
        Harness harness =
            new Harness(5, toolCallTurn("run_code", RUN), toolCallTurn("run_code", RUN), doneTurn("It timed out; I will sample."));
        harness.workbench.nextView = JSON.createObjectNode().put("status", "timeout");

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals("timeout", parse(lastToolResult(harness.model, 3)).path("untrusted_sandbox_output").path("status").asText());
        assertFalse(lastToolResult(harness.model, 3).error());
        assertEquals(2, harness.workbench.runs.size());
        assertEquals("It timed out; I will sample.", response.response());
    }

    @Test
    void aWorkbenchErrorGivesTheModelAPlainToolErrorAndTheChatKeepsWorking() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("The workbench is down."));
        harness.workbench.failure = new WorkbenchException("The analysis workbench could not be reached.");

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        ToolResultEntry result = lastToolResult(harness.model);
        assertTrue(result.error());
        assertEquals("The analysis workbench could not be reached.", result.content());
        assertEquals("The workbench is down.", response.response());
    }

    @Test
    void anUnexpectedFailureNeverPutsAStackTraceOrItsMessageInFrontOfTheModel() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), toolCallTurn("describe_data", "{}"), doneTurn("Unavailable."));
        harness.workbench.failure =
            new IllegalStateException("socket /var/run/docker.sock refused at edu.harvard.Secret.run(Secret.java:9)");

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        for (int call : new int[] {2, 3}) {
            ToolResultEntry result = lastToolResult(harness.model, call);
            assertTrue(result.error());
            assertFalse(result.content().contains("docker.sock"), result.content());
            assertFalse(result.content().contains("edu.harvard"), result.content());
            assertFalse(result.content().contains("Exception"), result.content());
        }
        assertEquals("Unavailable.", response.response());
    }

    @Test
    void theResponseCarriesViewReferencesAndNoViewContent() throws Exception {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("Done."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(List.of("view-1"), response.views());
        String body = JSON.writeValueAsString(response);
        assertTrue(body.contains("view-1"));
        assertFalse(body.contains(CANARY), body);
    }

    @Test
    void aTurnWithNoRunsHasNoViewsField() throws Exception {
        Harness harness = new Harness(5, doneTurn("Hi."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertNull(response.views());
        assertFalse(JSON.writeValueAsString(response).contains("views"));
    }

    @Test
    void theConversationStoreHoldsTheCodeAndWhetherItRanButNeverItsOutput() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("Done."));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        List<ConversationTurn> turns = harness.store.turns(new ConversationStore.Key(OWNER, "conv-1"));
        ConversationTurn.ToolOutput stored = turns.get(0).toolResults().get(0);
        assertEquals("call-run_code", stored.callId());
        assertEquals("run_code", stored.toolName());
        assertTrue(stored.argumentsJson().contains("print(df.age.mean())"));
        assertEquals("succeeded (cell_id: cell-1)", stored.content());
    }

    @Test
    void aCellThatErroredOrTimedOutIsStoredWithHowItEnded() {
        for (CellOutcome outcome : List.of(CellOutcome.ERRORED, CellOutcome.TIMED_OUT)) {
            Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("Done."));
            harness.workbench.nextOutcome = outcome;

            harness.loop.handleWorkbench(REQUEST, CALLER);

            ConversationTurn.ToolOutput stored =
                harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")).get(0).toolResults().get(0);
            assertEquals(outcome.name().toLowerCase(java.util.Locale.ROOT) + " (cell_id: cell-1)", stored.content());
            assertTrue(stored.argumentsJson().contains("print(df.age.mean())"));
        }
    }

    @Test
    void aConversationIdThatIsNotAPlainNameIsRefusedBeforeItReachesTheWorkbench() {
        for (String id : List.of("../x", "a b", "line\nbreak", "x".repeat(129))) {
            Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
            ChatRequest request = new ChatRequest("analyse", id, "req-1", null, null, null);

            PicsureException refused = assertThrows(PicsureException.class, () -> harness.loop.handleWorkbench(request, CALLER));

            assertEquals(HttpStatus.BAD_REQUEST, refused.getStatus());
            assertTrue(harness.workbench.runs.isEmpty());
        }
    }

    @Test
    void aWorkbenchFailureStoresNoCellBecauseItSaysNothingAboutTheCode() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("Done."));
        harness.workbench.failure = new WorkbenchException("sandbox down");

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")).get(0).toolResults().isEmpty());
    }

    @Test
    void theCellRunsInTheConversationsOwnKernelAndAFailedTurnResetsOnlyThatOne() {
        Harness ran = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
        ran.loop.handleWorkbench(REQUEST, CALLER);
        assertEquals("conv-1", ran.workbench.lastConversation);
        assertEquals(3, ran.workbench.lastMaxKernels, "the cap on kernels is sent with every run");

        Harness failed = new Harness(5, toolCallTurn("run_code", RUN));
        failed.model.failOnCall = 2;
        assertThrows(PicsureException.class, () -> failed.loop.handleWorkbench(REQUEST, CALLER));
        assertEquals(List.of("conv-1"), failed.workbench.resetConversations);
    }

    @Test
    void describeDataOutputIsNotStored() {
        Harness harness = new Harness(5, toolCallTurn("describe_data", "{}"), doneTurn("Done."));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")).get(0).toolResults().isEmpty());
    }

    @Test
    void sandboxOutputNeverTeachesThePathGuard() {
        String path = "\\phs000001\\age\\";
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
        harness.workbench.nextView = JSON.createObjectNode().put("stdout", path);

        harness.loop.handleWorkbench(REQUEST, CALLER);
        TurnState later = new TurnState(null);
        EarlierTurns.learnInto(later, harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")));

        String call = "{\"conceptPath\":\"" + path.replace("\\", "\\\\") + "\"}";
        assertNotNull(later.conceptPaths.firstUnseenIn(call), "a path printed by the sandbox is still unseen");
    }

    @Test
    void droppingTheOwnerClosesTheirWorkbenchSession() {
        FakeWorkbench workbench = new FakeWorkbench();
        List<Consumer<String>> listeners = new ArrayList<>();
        ConversationStore store = new ConversationStore() {
            @Override
            public List<ConversationTurn> turns(Key key) {
                return List.of();
            }

            @Override
            public void append(Key key, ConversationTurn turn) {}

            @Override
            public void onOwnerDropped(Consumer<String> listener) {
                listeners.add(listener);
            }
        };

        List<Runnable> queued = new ArrayList<>();
        new WorkbenchTools(workbench, JSON, store, 5, Duration.ofSeconds(30), 2, queued::add);
        listeners.forEach(listener -> listener.accept("user:user-1"));

        assertTrue(workbench.closed.isEmpty(), "the store's call returns before the sandbox is touched");
        queued.forEach(Runnable::run);
        assertEquals(List.of("user:user-1"), workbench.closed);
    }

    @Test
    void aQueuedCloseIsSkippedWhenTheOwnerHasUsedTheWorkbenchSinceTheDrop() {
        FakeWorkbench workbench = new FakeWorkbench();
        List<Consumer<String>> listeners = new ArrayList<>();
        ConversationStore store = new ConversationStore() {
            @Override
            public List<ConversationTurn> turns(Key key) {
                return List.of();
            }

            @Override
            public void append(Key key, ConversationTurn turn) {}

            @Override
            public void onOwnerDropped(Consumer<String> listener) {
                listeners.add(listener);
            }
        };
        List<Runnable> queued = new ArrayList<>();
        WorkbenchTools tools = new WorkbenchTools(workbench, JSON, store, 5, Duration.ofSeconds(30), 2, queued::add);

        tools.call("run_code", readTree(RUN), "user:before", new TurnState(null));
        listeners.forEach(listener -> listener.accept("user:before"));
        listeners.forEach(listener -> listener.accept("user:back"));
        listeners.forEach(listener -> listener.accept("user:gone"));
        listeners.forEach(listener -> listener.accept("user:rejected"));
        tools.call("run_code", readTree(RUN), "user:back", new TurnState(null));
        tools.call("run_code", readTree("{\"language\":\"r\",\"code\":\"x\"}"), "user:rejected", new TurnState(null));
        queued.forEach(Runnable::run);

        assertEquals(List.of("user:before", "user:gone", "user:rejected"), workbench.closed);
    }

    @Test
    void aRunThatNeverReachedTheWorkbenchIsNotStoredAsAFailedCell() {
        Harness harness = new Harness(5, toolCallTurn("run_code", "{\"language\":\"r\",\"code\":\"x\"}"), doneTurn("Done."));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")).get(0).toolResults().isEmpty());
    }

    @Test
    void shutdownClosesEverySessionAndAFailingCloseAllDoesNotEscape() {
        FakeWorkbench workbench = new FakeWorkbench();
        new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 2).shutdown();
        assertTrue(workbench.closedAll);

        AnalysisWorkbench failing = new FakeWorkbench() {
            @Override
            public void closeAll() {
                throw new IllegalStateException("sandbox down");
            }
        };
        new WorkbenchTools(failing, JSON, 5, Duration.ofSeconds(30), 2).shutdown();
    }

    @Test
    void aFailingKernelResetIsLoggedAndDoesNotEscape() {
        AnalysisWorkbench workbench = new FakeWorkbench() {
            @Override
            public void resetKernel(String owner, String conversationId) {
                throw new IllegalStateException("sandbox down");
            }
        };

        new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 2).resetKernel("user:user-1", "conv-1");
    }

    @Test
    void aTurnCutOffAfterRunningCodeKeepsItsKernelSoItCanBeContinued() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(ToolUseLoopService.CONTINUE_TEXT, response.response());
        assertTrue(harness.workbench.kernelResets.isEmpty());
        assertTrue(harness.workbench.closed.isEmpty());
    }

    @Test
    void aTurnThatFailsAfterRunningCodeRestartsTheKernelAndKeepsTheSession() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
        harness.model.failOnCall = 2;

        assertThrows(PicsureException.class, () -> harness.loop.handleWorkbench(REQUEST, CALLER));

        assertEquals(List.of(OWNER), harness.workbench.kernelResets);
        assertTrue(harness.workbench.closed.isEmpty());
    }

    @Test
    void aTurnThatAnswersOrNeverRanCodeLeavesTheSessionAlone() {
        Harness answered = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("ok"));
        answered.loop.handleWorkbench(REQUEST, CALLER);
        Harness noCode = new Harness(5, doneTurn("ok"));
        noCode.model.failOnCall = 1;
        assertThrows(PicsureException.class, () -> noCode.loop.handleWorkbench(REQUEST, CALLER));

        assertTrue(answered.workbench.kernelResets.isEmpty());
        assertTrue(noCode.workbench.kernelResets.isEmpty());
    }

    @Test
    void thePromptTellsTheModelToWriteSelfContainedCells() {
        Harness harness = new Harness(5, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.model.lastSystemPrompt.contains("self-contained"));
    }

    @Test
    void thePromptTellsTheModelNeverToPrintRows() {
        Harness harness = new Harness(5, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.model.lastSystemPrompt.contains("Never print, display or return rows of the data"));
        assertTrue(harness.model.lastSystemPrompt.contains("no head()"));
    }

    private static ToolResultEntry lastToolResult(FakeModel model) {
        return lastToolResult(model, model.histories.size());
    }

    private static ToolResultEntry lastToolResult(FakeModel model, int callNumber) {
        List<ConversationEntry> history = model.histories.get(callNumber - 1);
        return (ToolResultEntry) history.get(history.size() - 1);
    }

    private static JsonNode readTree(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(json, e);
        }
    }

    private static JsonNode parse(ToolResultEntry entry) {
        try {
            return JSON.readTree(entry.content());
        } catch (Exception e) {
            throw new AssertionError(entry.content(), e);
        }
    }

    @Test
    void theReplyListsEachCellInRunOrderWithTheModelsCodeAndHowItEnded() {
        Harness harness = new Harness(
            5, toolCallTurn("run_code", RUN), toolCallTurn("run_code", "{\"language\":\"python\",\"code\":\"df.shape\"}"), doneTurn("done")
        );
        harness.workbench.nextOutcome = CellOutcome.ERRORED;

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(
            List.of(
                new CellEntry("cell-1", "python", "print(df.age.mean())", CellOutcome.ERRORED, "view-1"),
                new CellEntry("cell-2", "python", "df.shape", CellOutcome.ERRORED, "view-2")
            ), response.cells()
        );
    }

    @Test
    void aCellsEntryHoldsTheCodeOnlyNeverTheOutputOrTheViewContent() throws Exception {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("done"));
        harness.workbench.nextView = JSON.createObjectNode().put("stdout", CANARY);

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        String cells = JSON.writeValueAsString(response.cells());
        assertFalse(cells.contains(CANARY), cells);
        assertTrue(cells.contains("print(df.age.mean())"), cells);
        assertEquals("[\"cellId\",\"language\",\"code\",\"outcome\",\"viewRef\"]", fieldNames(response.cells().get(0)));
    }

    @Test
    void aValueInACellsFullViewIsNotInTheConversationStoreOrAnyLogAtDebugLevel() throws Exception {
        ch.qos.logback.classic.Logger root =
            (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ch.qos.logback.classic.Level before = root.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        root.setLevel(ch.qos.logback.classic.Level.DEBUG);
        root.addAppender(appender);
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("done"));
        harness.workbench.nextView = JSON.createObjectNode().put("stdout", CANARY);
        try {
            harness.loop.handleWorkbench(REQUEST, CALLER);
        } finally {
            root.detachAppender(appender);
            root.setLevel(before);
        }

        assertFalse(appender.list.isEmpty(), "the capture saw no log lines, so it proves nothing");
        for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains(CANARY), event.getFormattedMessage());
        }
        String stored = JSON.writeValueAsString(harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")));
        assertFalse(stored.contains(CANARY), stored);
        assertTrue(stored.contains("print(df.age.mean())"), stored);
    }

    @Test
    void aTurnThatRanNoCodeCarriesNoCellsAndACellWithNoViewLeavesViewRefOut() throws Exception {
        assertNull(new Harness(5, doneTurn("hello")).loop.handleWorkbench(REQUEST, CALLER).cells());

        String json = JSON.writeValueAsString(new CellEntry("c1", "python", "x", CellOutcome.TIMED_OUT, null));
        assertFalse(json.contains("viewRef"), json);
        assertTrue(json.contains("\"outcome\":\"TIMED_OUT\""), json);
        assertNull(JSON.readTree(JSON.writeValueAsString(ChatResponse.textOnly("hi"))).get("cells"));
        assertNull(JSON.readTree(JSON.writeValueAsString(ChatResponse.textOnly("hi").withUnfinished(false))).get("unfinished"));
    }

    @Test
    void aCellIsListedAsRunningBeforeTheWorkbenchReturns() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("done"));
        TurnProgress progress = new TurnProgress();
        List<TurnProgress.View> duringRun = new ArrayList<>();
        harness.workbench.onRun = () -> duringRun.add(progress.snapshot());

        harness.loop.handleWorkbench(REQUEST, CALLER, progress);

        assertEquals(
            List.of(new ProgressCell(null, "python", "print(df.age.mean())", "running", null, null)), duringRun.getFirst().cells()
        );
        assertEquals(
            List.of(new ProgressCell("cell-1", "python", "print(df.age.mean())", "done", CellOutcome.SUCCEEDED, "view-1")),
            progress.snapshot().cells()
        );
    }

    @Test
    void aProgressEntryHoldsNoOutput() throws Exception {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("done"));
        harness.workbench.nextView = JSON.createObjectNode().put("stdout", CANARY);
        TurnProgress progress = new TurnProgress();

        harness.loop.handleWorkbench(REQUEST, CALLER, progress);

        String sent = JSON.writeValueAsString(progress.snapshot());
        assertTrue(sent.contains("print(df.age.mean())"), sent);
        assertFalse(sent.contains(CANARY), sent);
    }

    @Test
    void aCellTheWorkbenchFailedToRunLeavesNoProgressEntryAndNoErrorText() {
        for (RuntimeException failure : List.of(new WorkbenchException("sandbox down"), new IllegalStateException("socket refused"))) {
            Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("done"));
            harness.workbench.failure = failure;
            TurnProgress progress = new TurnProgress();
            List<TurnProgress.View> duringRun = new ArrayList<>();
            harness.workbench.onRun = () -> duringRun.add(progress.snapshot());

            harness.loop.handleWorkbench(REQUEST, CALLER, progress);

            assertEquals(1, duringRun.getFirst().cells().size());
            assertTrue(progress.snapshot().cells().isEmpty());
        }
    }

    private static String fieldNames(CellEntry entry) {
        List<String> names = new ArrayList<>();
        JSON.valueToTree(entry).fieldNames().forEachRemaining(names::add);
        return JSON.valueToTree(names).toString();
    }

    /** Eight tool turns use up the loop's model calls with the last call still wanted; the text is what a ninth call would get back. */
    private static ModelTurnResult[] stepLimitTurns(ModelTurnResult earlier, ModelTurnResult pending, String wrapUp) {
        List<ModelTurnResult> turns = new ArrayList<>(Collections.nCopies(7, earlier));
        turns.add(pending);
        turns.add(doneTurn(wrapUp));
        return turns.toArray(ModelTurnResult[]::new);
    }

    @Test
    void atTheStepLimitWithCodeStillWaitingToRunTheModelDoesNotGetToWriteResults() {
        ModelTurnResult run = toolCallTurn("run_code", RUN);
        Harness harness = new Harness(8, stepLimitTurns(run, run, "Table 1: mean BMI 30.84"));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(ToolUseLoopService.UNFINISHED_ANALYSIS_TEXT, response.response());
        assertEquals(Boolean.TRUE, response.unfinished());
        assertEquals(8, harness.model.histories.size(), "the model is not asked to wrap up");
        assertEquals(7, response.cells().size(), "what did run is still shown");
    }

    @Test
    void atTheStepLimitWithNoCellThatSucceededTheModelDoesNotGetToWriteResults() {
        Harness harness =
            new Harness(8, stepLimitTurns(toolCallTurn("run_code", RUN), toolCallTurn("describe_data", "{}"), "Table 1: mean BMI 30.84"));
        harness.workbench.nextOutcome = CellOutcome.ERRORED;

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(ToolUseLoopService.UNFINISHED_ANALYSIS_TEXT, response.response());
    }

    @Test
    void atTheStepLimitAfterCodeThatSucceededTheModelStillSummarizesIt() {
        Harness harness =
            new Harness(8, stepLimitTurns(toolCallTurn("run_code", RUN), toolCallTurn("describe_data", "{}"), "The mean age is 54."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals("The mean age is 54.", response.response());
        assertNull(response.unfinished());
    }

    @Test
    void thePromptSaysToRunGivenCodeExactlyAndNeverToReportAResultNoRunReturned() {
        Harness harness = new Harness(5, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.model.lastSystemPrompt.contains("exactly that code"), harness.model.lastSystemPrompt);
        assertTrue(harness.model.lastSystemPrompt.contains("unless a run_code call"), harness.model.lastSystemPrompt);
    }

    @Test
    void thePromptAsksForCodeThatRunsOnOlderPythonBecauseTheResearcherMayRunTheDownload() {
        Harness harness = new Harness(5, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.model.lastSystemPrompt.contains("Python 3.8"), harness.model.lastSystemPrompt);
        assertTrue(harness.model.lastSystemPrompt.contains("backslash inside an f-string"), harness.model.lastSystemPrompt);
    }

    @Test
    void thePromptAsksForChartsToBeShownBecauseASavedOneNeverReachesTheResearcher() {
        Harness harness = new Harness(5, doneTurn("ok"));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        assertTrue(harness.model.lastSystemPrompt.contains("plt.show()"), harness.model.lastSystemPrompt);
    }

    private static final String CLAIM = "I've run the code `x = 1`. The variable x now has the value 1.";

    @Test
    void aReplyThatSaysCodeRanWhenNoneDidIsSentBackOnceAndTheModelThenRunsIt() {
        Harness harness = new Harness(5, doneTurn(CLAIM), toolCallTurn("run_code", RUN), doneTurn("It ran."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(1, harness.workbench.runs.size());
        assertEquals("It ran.", response.response());
        assertTrue(
            harness.model.histories.get(1).stream().anyMatch(
                entry -> entry instanceof ConversationEntry.UserEntry user
                    && user.text().equals(ToolUseLoopService.CODE_CLAIM_REPAIR_MESSAGE)
            )
        );
    }

    @Test
    void aReplyThatRecountsEarlierCodeIsKeptWhenTheResearcherAskedAboutTheEarlierCode() {
        ChatRequest asking =
            new ChatRequest("What code did you run earlier? Quote the variable name.", "conv-1", "req-1", null, null, null);
        Harness harness = new Harness(5, doneTurn(CLAIM));

        assertEquals(CLAIM, harness.loop.handleWorkbench(asking, CALLER).response());
        assertTrue(harness.workbench.runs.isEmpty());
    }

    @Test
    void aMessageThatAsksForAnotherRunIsNotTakenForAQuestionAboutEarlierCode() {
        ChatRequest again = new ChatRequest("Run it again, like before.", "conv-1", "req-1", null, null, null);
        Harness harness = new Harness(5, doneTurn(CLAIM));

        assertEquals(ToolUseLoopService.NO_CODE_RAN_TEXT, harness.loop.handleWorkbench(again, CALLER).response());
    }

    @Test
    void aReplyThatStillSaysCodeRanAfterTheCorrectionIsReplacedWithAPlainStatement() {
        Harness harness = new Harness(5, doneTurn(CLAIM));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(ToolUseLoopService.NO_CODE_RAN_TEXT, response.response());
        assertTrue(harness.workbench.runs.isEmpty());
        // What is kept to replay is the statement, not the claim the model would otherwise copy.
        assertEquals(ToolUseLoopService.NO_CODE_RAN_TEXT, harness.store.turns(new ConversationStore.Key(OWNER, "conv-1")).get(0).reply());
    }

    @Test
    void aReplyThatSaysCodeRanAfterItDidRunIsLeftAlone() {
        Harness harness = new Harness(5, toolCallTurn("run_code", RUN), doneTurn("The code ran and printed 45."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals("The code ran and printed 45.", response.response());
        assertEquals(2, harness.model.histories.size());
    }

    @Test
    void aReplyThatOffersToRunCodeOrSaysNothingRanIsLeftAlone() {
        for (
            String text : List.of(
                "I haven't run anything yet. Would you like me to run it?", "I can run that for you once data is loaded.",
                "Nothing was executed: say \"run it\" and I will."
            )
        ) {
            Harness harness = new Harness(5, doneTurn(text));

            assertEquals(text, harness.loop.handleWorkbench(REQUEST, CALLER).response());
            assertEquals(1, harness.model.histories.size());
        }
    }

    @Test
    void thePlainChatEndpointNeverOffersCodeSoItsRepliesAreNotChecked() {
        Harness harness = new Harness(5, doneTurn(CLAIM));

        assertEquals(CLAIM, harness.loop.handle(REQUEST, CALLER).response());
    }

    @Test
    void onlyTheWorkbenchIsToldItCanLoadVariablesWithoutSelectingThem() {
        String selectOnly = "{\"query\":{\"addSelect\":[]}}";
        Harness workbench = new Harness(5, toolCallTurn("propose_query", selectOnly), doneTurn("ok"));
        workbench.loop.handleWorkbench(REQUEST, CALLER);
        Harness plain = new Harness(5, toolCallTurn("propose_query", selectOnly), doneTurn("ok"));
        plain.loop.handle(REQUEST, CALLER);

        assertEquals(ProposalRules.CONFIRM_SELECTION + ProposalRules.LOAD_INSTEAD, lastToolResult(workbench.model).content());
        assertEquals(ProposalRules.CONFIRM_SELECTION, lastToolResult(plain.model).content());
    }

    private static ModelTurnResult doneTurn(String text) {
        return new ModelTurnResult(true, text, List.of(), 10, 5);
    }

    private static ModelTurnResult toolCallTurn(String tool, String arguments) {
        return new ModelTurnResult(false, null, List.of(new RequestedToolCall("call-" + tool, tool, arguments)), 10, 5);
    }

    private static ModelTurnResult runCodeTurn(int calls) {
        return new ModelTurnResult(
            false, null,
            java.util.stream.IntStream.range(0, calls).mapToObj(i -> new RequestedToolCall("call-" + i, "run_code", RUN)).toList(), 10, 5
        );
    }

    private static final class Harness {

        final FakeModel model;
        final FakeWorkbench workbench = new FakeWorkbench();
        final FakeGateway gateway = new FakeGateway();
        final ConversationStore store = ToolUseLoopService.newConversationStore();
        final ToolUseLoopService loop;

        Harness(int maxRuns, ModelTurnResult... turns) {
            model = new FakeModel(turns);
            WorkbenchTools tools = new WorkbenchTools(workbench, JSON, maxRuns, Duration.ofSeconds(30), 3);
            loop = new ToolUseLoopService(model, gateway, new ProposeQueryTool(JSON), 8, Set.of(), store, tools);
        }
    }

    private static final class FakeModel implements ConverseModelClient {

        private final Deque<ModelTurnResult> turns;
        final List<List<ConversationEntry>> histories = new ArrayList<>();
        String lastSystemPrompt;
        int failOnCall;
        List<String> lastToolNames = List.of();

        FakeModel(ModelTurnResult... turns) {
            this.turns = new ArrayDeque<>(List.of(turns));
        }

        @Override
        public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
            lastSystemPrompt = systemPrompt;
            lastToolNames = tools.stream().map(ToolDefinition::name).toList();
            histories.add(List.copyOf(history));
            if (histories.size() == failOnCall) {
                throw new IllegalStateException("model down");
            }
            return turns.size() > 1 ? turns.poll() : turns.peek();
        }
    }

    private static final class FakeGateway implements McpToolGateway {

        final List<String> calls = new ArrayList<>();

        @Override
        public List<ToolDefinition> listTools(CallerContext caller) {
            return List.of();
        }

        @Override
        public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
            calls.add(name);
            return ToolResult.success("{}");
        }
    }

    /** The full view, which the browser would show, holds a canary the interface never hands to the loop. */
    private static class FakeWorkbench implements AnalysisWorkbench {

        final List<String> runs = new ArrayList<>();
        final List<String> closed = new ArrayList<>();
        final List<String> kernelResets = new ArrayList<>();
        boolean closedAll;
        final List<String> resetConversations = new ArrayList<>();
        String lastOwner;
        String lastConversation;
        int lastMaxKernels;
        CellOutcome nextOutcome = CellOutcome.SUCCEEDED;
        Duration lastTimeout;
        RuntimeException failure;
        /** Called when a run reaches the workbench, before it returns or fails. */
        Runnable onRun = () -> {
        };
        DataSchema schema = new DataSchema(List.of());
        JsonNode nextView = JSON.createObjectNode().put("stdout", "mean 54");
        private int cells;

        @Override
        public CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner) {
            onRun.run();
            if (failure != null) {
                throw failure;
            }
            runs.add(code);
            lastOwner = owner;
            lastConversation = conversationId;
            lastMaxKernels = maxKernelsPerOwner;
            lastTimeout = timeout;
            cells++;
            return new CellResult("cell-" + cells, new ModelView(nextView), "view-" + cells, nextOutcome);
        }

        @Override
        public List<String> loadData(String owner, String name, java.io.InputStream content) {
            throw new UnsupportedOperationException("the chat tests never load data");
        }

        @Override
        public DataSchema schema(String owner) {
            if (failure != null) {
                throw failure;
            }
            return schema;
        }

        @Override
        public void close(String owner, CloseReason reason) {
            assertEquals(CloseReason.CONVERSATIONS_DROPPED, reason);
            closed.add(owner);
        }

        @Override
        public void close(String owner) {
            closed.add(owner);
        }

        @Override
        public void closeAll() {
            closedAll = true;
        }

        @Override
        public void resetKernel(String owner, String conversationId) {
            kernelResets.add(owner);
            resetConversations.add(conversationId);
        }
    }
}
