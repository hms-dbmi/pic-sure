package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** save_notebook and rerun_all: they replay the kept cells, compare output hashes, and tell the model which cells did not reproduce. */
class WorkbenchToolsReplayTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OWNER = "user:user-1";
    private static final ConversationStore.Key KEY = new ConversationStore.Key(OWNER, "conv-1");
    private static final OutputHashes H1 = new OutputHashes("s1", "f1");
    private static final OutputHashes H2 = new OutputHashes("s2", "f2");
    private static final OutputHashes H3 = new OutputHashes("s3", "f3");

    private final FakeCellWorkbench workbench = new FakeCellWorkbench();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private WorkbenchTools tools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs, 50);

    private static JsonNode args(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(json, e);
        }
    }

    private static String run(String code, String... replaces) {
        var node = JSON.createObjectNode().put("language", "python").put("code", code);
        var list = node.putArray("replaces");
        for (String id : replaces) {
            list.add(id);
        }
        return node.toString();
    }

    private TurnState state() {
        TurnState state = new TurnState(null);
        state.owner = OWNER;
        state.conversationId = "conv-1";
        state.workbenchOffered = true;
        return state;
    }

    private ToolResult call(String tool, String arguments) {
        return tools.call(tool, args(arguments), OWNER, state());
    }

    /** Runs a cell with the given output hashes, as the workbench reported them. */
    private void ran(String code, OutputHashes hashes, CellOutcome outcome, String... replaces) {
        workbench.hashesToGive.add(hashes);
        workbench.outcomes.add(outcome);
        call("run_code", run(code, replaces));
    }

    private CellLog log() {
        return logs.forKey(KEY);
    }

    private static JsonNode content(ToolResult result) {
        try {
            return JSON.readTree(result.content());
        } catch (Exception e) {
            throw new AssertionError(result.content(), e);
        }
    }

    private List<String> replayedCodes(int replay) {
        return workbench.replays.get(replay).stream().map(cell -> cell.code()).toList();
    }

    @Test
    void saveWithNoItemsSavesEveryKeptCellAndReplaysThemInRunOrder() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);

        ToolResult result = call("save_notebook", "{}");

        assertFalse(result.error(), result.content());
        assertEquals(List.of("one", "two"), replayedCodes(0));
        assertEquals(List.of("c1", "c2"), log().effectiveCellIds());
        assertEquals(java.util.Optional.empty(), log().layout(), "no items means the default layout, not a saved one");
        assertTrue(content(result).path("reproduced").asBoolean());
    }

    @Test
    void saveWithItemsKeepsOnlyTheListedCellsAndMarkdownAndReplaysOnlyThoseCells() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);

        ToolResult result = call("save_notebook", "{\"items\":[{\"markdown\":\"Intro\"},{\"cell_id\":\"c2\"}]}");

        assertFalse(result.error(), result.content());
        assertEquals(List.of(new NotebookItem.Markdown("Intro"), new NotebookItem.CellRef("c2")), log().layout().orElseThrow());
        assertEquals(List.of("two"), replayedCodes(0));
        assertTrue(log().reproduced());
    }

    @Test
    void anItemOrderIsTheReplayOrder() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);

        call("save_notebook", "{\"items\":[{\"cell_id\":\"c2\"},{\"cell_id\":\"c1\"}]}");

        assertEquals(List.of("two", "one"), replayedCodes(0));
    }

    @Test
    void aCellThatIsUnknownDroppedReplacedOrFailedIsAToolErrorAndNothingIsSavedOrReplayed() {
        ran("failed", H1, CellOutcome.ERRORED);
        ran("fixed", H2, CellOutcome.SUCCEEDED, "c1");
        ran("scratch", H3, CellOutcome.SUCCEEDED);
        call("drop_cell", "{\"cell_id\":\"c3\"}");
        ran("old", H1, CellOutcome.SUCCEEDED);
        ran("new", H2, CellOutcome.SUCCEEDED, "c4");

        for (String id : List.of("c1", "c3", "c4", "c99")) {
            ToolResult result = call("save_notebook", "{\"items\":[{\"cell_id\":\"" + id + "\"}]}");

            assertTrue(result.error(), id);
            assertTrue(result.content().contains(id), result.content());
        }
        assertTrue(workbench.replays.isEmpty());
        assertEquals(java.util.Optional.empty(), log().layout());
    }

    @Test
    void malformedItemsAreToolErrorsAndNothingIsSavedOrReplayed() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        List<String> bad = List.of(
            "{\"items\":\"c1\"}", "{\"items\":{}}", "{\"items\":[\"c1\"]}", "{\"items\":[{}]}",
            "{\"items\":[{\"cell_id\":\"c1\",\"markdown\":\"x\"}]}", "{\"items\":[{\"cell_id\":5}]}", "{\"items\":[{\"markdown\":\"\"}]}",
            "{\"items\":[{\"markdown\":\"   \"}]}", "{\"items\":[{\"markdown\":7}]}",
            "{\"items\":[{\"cell_id\":\"c1\"},{\"cell_id\":\"c1\"}]}", "{\"items\":[{\"markdown\":\"only words\"}]}",
            "{\"items\":[{\"code\":\"import os\"}]}", "[]"
        );

        for (String arguments : bad) {
            assertTrue(call("save_notebook", arguments).error(), arguments);
        }
        assertTrue(workbench.replays.isEmpty());
        assertEquals(java.util.Optional.empty(), log().layout());
    }

    @Test
    void markdownLongerThanTheLimitIsRefused() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        String long_ = "x".repeat(WorkbenchTools.MAX_MARKDOWN_CHARS + 1);

        ToolResult result = call("save_notebook", "{\"items\":[{\"markdown\":\"" + long_ + "\"},{\"cell_id\":\"c1\"}]}");

        assertTrue(result.error());
        assertTrue(workbench.replays.isEmpty());
    }

    @Test
    void matchingHashesGiveReproducedTrueAndTheLogRemembersIt() {
        ran("one", H1, CellOutcome.SUCCEEDED);

        JsonNode answer = content(call("save_notebook", "{}"));

        assertTrue(answer.path("reproduced").asBoolean());
        assertEquals(1, answer.path("cells_replayed").asInt());
        assertTrue(answer.path("mismatched_cells").isEmpty());
        assertTrue(log().reproduced());
    }

    @Test
    void oneDifferingStrictHashNamesThatCellAndLeavesTheDownloadNotReproduced() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);
        workbench.nextReplay = new ReplayResult(
            List.of(H1, new OutputHashes("different", H2.figures())), List.of(CellOutcome.SUCCEEDED, CellOutcome.SUCCEEDED)
        );

        ToolResult result = call("save_notebook", "{}");

        assertFalse(result.error(), "a mismatch is a result for the model, not a tool error: " + result.content());
        JsonNode answer = content(result);
        assertFalse(answer.path("reproduced").asBoolean());
        assertEquals("c2", answer.path("mismatched_cells").get(0).asText());
        assertEquals(1, answer.path("mismatched_cells").size());
        assertFalse(log().reproduced());
        assertNotNull(answer.path("advice").asText(null), "the model is told how to fix it");
    }

    @Test
    void aFigureOnlyDifferenceIsAWarningAndStillReproduced() {
        ran("plot", H1, CellOutcome.SUCCEEDED);
        workbench.nextReplay = new ReplayResult(List.of(new OutputHashes(H1.strict(), "other-png")), List.of(CellOutcome.SUCCEEDED));

        JsonNode answer = content(call("save_notebook", "{}"));

        assertTrue(answer.path("reproduced").asBoolean());
        assertEquals("c1", answer.path("figure_differences").get(0).asText());
        assertTrue(log().reproduced());
    }

    @Test
    void aCellThatDidNotSucceedInTheReplayIsNamedAndTheCellsAfterItWereNotRun() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);
        ran("three", H3, CellOutcome.SUCCEEDED);
        workbench.nextReplay = new ReplayResult(List.of(H1, H2), List.of(CellOutcome.SUCCEEDED, CellOutcome.ERRORED));

        JsonNode answer = content(call("save_notebook", "{}"));

        assertFalse(answer.path("reproduced").asBoolean());
        assertEquals("c2", answer.path("mismatched_cells").get(0).asText());
        assertEquals("c3", answer.path("not_run").get(0).asText());
    }

    @Test
    void aCellWithNoRecordedHashCannotBeVouchedFor() {
        call("run_code", run("one")); // the fake answers no hashes unless some were queued
        workbench.nextReplay = new ReplayResult(List.of(H1), List.of(CellOutcome.SUCCEEDED));

        JsonNode answer = content(call("save_notebook", "{}"));

        assertFalse(answer.path("reproduced").asBoolean());
        assertEquals("c1", answer.path("mismatched_cells").get(0).asText());
    }

    @Test
    void theReplayRunsOnlyTheKeptCellsInRunOrder() {
        ran("failed", H1, CellOutcome.ERRORED);
        ran("fixed", H2, CellOutcome.SUCCEEDED, "c1");
        ran("scratch", H3, CellOutcome.SUCCEEDED);
        call("drop_cell", "{\"cell_id\":\"c3\"}");
        ran("last", H1, CellOutcome.SUCCEEDED);
        ran("slow", H2, CellOutcome.TIMED_OUT);

        call("save_notebook", "{}");

        assertEquals(List.of("fixed", "last"), replayedCodes(0));
    }

    @Test
    void withNoKeptCellsBothToolsAreToolErrorsAndNothingIsReplayed() {
        ran("failed", H1, CellOutcome.ERRORED);

        for (String tool : List.of("save_notebook", "rerun_all")) {
            ToolResult result = call(tool, "{}");

            assertTrue(result.error(), tool);
            assertFalse(result.content().contains("failed"), "no cell text is echoed: " + result.content());
        }
        assertTrue(workbench.replays.isEmpty());
    }

    @Test
    void aWorkbenchFailureIsAToolErrorInPlainWordsAndTheDownloadIsNotReproduced() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        call("save_notebook", "{}");
        assertTrue(log().reproduced());
        workbench.replayFailure = new WorkbenchException("The analysis sandbox stopped and its data was removed. Load the cohort again.");

        ToolResult result = call("save_notebook", "{}");

        assertTrue(result.error());
        assertTrue(result.content().contains("Load the cohort again"), result.content());
        assertFalse(log().reproduced());
    }

    @Test
    void anUnexpectedFailureIsTheGenericUnavailableMessage() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        workbench.replayFailure = new IllegalStateException("secret internals");

        ToolResult result = call("save_notebook", "{}");

        assertTrue(result.error());
        assertEquals(WorkbenchTools.UNAVAILABLE_RESULT, result.content());
    }

    @Test
    void rerunAllReplaysEveryKeptCellButSavesNoLayout() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);

        ToolResult result = call("rerun_all", "{}");

        assertFalse(result.error(), result.content());
        assertEquals(List.of("one", "two"), replayedCodes(0));
        assertEquals(java.util.Optional.empty(), log().layout());
        assertTrue(log().reproduced(), "with no saved layout the download holds exactly these cells");
    }

    @Test
    void rerunAllCannotVouchForASmallerSavedLayout() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);
        call("save_notebook", "{\"items\":[{\"cell_id\":\"c1\"}]}");

        call("rerun_all", "{}");

        assertEquals(List.of("one", "two"), replayedCodes(1));
        assertFalse(log().reproduced(), "the download holds only c1, and rerun_all replayed c1 and c2");
    }

    @Test
    void aCellRunAfterTheSaveMakesTheVerdictStale() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        call("save_notebook", "{}");
        assertTrue(log().reproduced());

        ran("two", H2, CellOutcome.SUCCEEDED);

        assertFalse(log().reproduced());
    }

    @Test
    void whatTheReplayProducedNeverEntersTheLog() {
        ran("one", H1, CellOutcome.SUCCEEDED);
        long before = log().version();
        int cells = log().kept().size();

        call("rerun_all", "{}");

        assertEquals(cells, log().kept().size());
        assertEquals(before, log().version(), "a replay changes the log only by recording its verdict");
    }

    @Test
    void moreKeptCellsThanTheReplayLimitIsRefusedBeforeTheWorkbenchIsAsked() {
        tools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs, 2);
        ran("one", H1, CellOutcome.SUCCEEDED);
        ran("two", H2, CellOutcome.SUCCEEDED);
        ran("three", H3, CellOutcome.SUCCEEDED);

        ToolResult result = call("save_notebook", "{}");

        assertTrue(result.error());
        assertTrue(result.content().contains("2"), "the limit is named: " + result.content());
        assertTrue(workbench.replays.isEmpty());
    }

    @Test
    void aReplayCountsAgainstThePerTurnLimitOnRuns() {
        tools = new WorkbenchTools(workbench, JSON, 1, Duration.ofSeconds(30), 3, logs, 50);
        TurnState state = state();
        tools.call("run_code", args(run("one")), OWNER, state);

        ToolResult result = tools.call("save_notebook", args("{}"), OWNER, state);

        assertTrue(result.error());
        assertEquals(WorkbenchTools.LIMIT_REACHED_RESULT, result.content());
        assertTrue(state.toolsStopped);
        assertTrue(workbench.replays.isEmpty());
    }

    @Test
    void theToolsAreOffered() {
        List<String> names = tools.definitions().stream().map(definition -> definition.name()).toList();

        assertTrue(names.containsAll(List.of("save_notebook", "rerun_all")), names.toString());
        assertTrue(WorkbenchTools.NAMES.containsAll(List.of("save_notebook", "rerun_all")));
    }
}
