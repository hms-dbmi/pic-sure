package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import edu.harvard.hms.dbmi.avillach.ai.chat.ReportDraft.Section;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayCell;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage;
import edu.harvard.hms.dbmi.avillach.ai.workbench.UiView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code read_results} and {@code save_report}: what the model may read again, what a report may hold, and what finishing one does. */
class ReportToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final String CANARY = "CANARY-7f3a";

    private static final class MapViews implements ViewSink {
        final Map<String, UiView> views = new HashMap<>();

        @Override
        public String put(String owner, String sessionId, UiView view) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<UiView> get(String owner, String ref) {
            return Optional.ofNullable(views.get(owner + "/" + ref));
        }

        @Override
        public void dropAll(String owner, String sessionId) {}
    }

    private final FakeCellWorkbench workbench = new FakeCellWorkbench();
    private final MapViews views = new MapViews();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private final TurnState state = new TurnState(null);
    private boolean on = true;

    ReportToolsTest() {
        state.owner = CALLER.owner();
        state.conversationId = "conv-1";
        workbench.hashes = new OutputHashes("s", "f");
    }

    private CellLog log() {
        return logs.forKey(new ConversationStore.Key(CALLER.owner(), "conv-1"));
    }

    private ToolResult call(String tool, String arguments) {
        ReportOutputs outputs =
            new ReportOutputs(new ViewRenderer(ViewRenderer.Limits.defaults()), new ModelViewGate(ModelViewGate.Limits.defaults()));
        WorkbenchTools tools =
            new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs, new ReportTools(views, outputs, JSON, on));
        try {
            return tools.call(tool, JSON.readTree(arguments), CALLER, state);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private ToolResult save(String arguments) {
        return call("save_report", arguments);
    }

    /** Runs a cell and holds its printed text as its view. */
    private void ran(String code, String... replaces) {
        state.codeRuns = 0;
        ObjectNode run = JSON.createObjectNode().put("language", "python").put("code", code);
        for (String id : replaces) {
            run.withArray("replaces").add(id);
        }
        assertThat(call("run_code", run.toString()).error()).isFalse();
    }

    private void shows(String view, String text) {
        SandboxMessage message = new SandboxMessage.Result(ModelViewGate.TEXT_MIME, TextNode.valueOf(text), null);
        views.views.put(CALLER.owner() + "/" + view, new UiView(List.of(message), "Patient ID"));
    }

    private static String text(String section, String markdown) {
        ObjectNode node = JSON.createObjectNode().put("section", section);
        node.putArray("items").addObject().put("markdown", markdown);
        return node.toString();
    }

    private static String report(String title, String... sections) {
        return "{\"title\":\"" + title + "\",\"sections\":[" + String.join(",", sections) + "]}";
    }

    private static String cells(String... ids) {
        ObjectNode node = JSON.createObjectNode().put("section", "results");
        for (String id : ids) {
            node.withArray("items").addObject().put("cell_id", id).put("caption", "Table for " + id);
        }
        return node.toString();
    }

    private void savedAllButResults() {
        assertThat(
            save(report("T", text("introduction", "i"), text("methods", "m"), text("discussion", "d"), text("conclusion", "c"))).error()
        ).isFalse();
    }

    @Test
    void readResultsGivesEachKeptCellsGatedView() throws Exception {
        ran("a");
        ran("b");
        ran("c");
        shows("view-1", "mean 4");
        shows("view-3", "   Patient ID  sex\n0  1234  " + CANARY + "\n");
        log().drop("c2");
        ran("d");

        ToolResult result = call("read_results", "{}");

        JsonNode results = JSON.readTree(result.content()).path("results");
        assertThat(results.findValuesAsText("cell_id")).containsExactly("c1", "c3", "c4");
        assertThat(results.get(0).path("untrusted_sandbox_output").toString()).contains("mean 4");
        assertThat(result.content()).doesNotContain(CANARY);
        assertThat(results.get(2).path("note").asText()).isEqualTo("This result is no longer in memory. Run the cell again to use it.");
        assertThat(call("read_results", "{\"cell_ids\":[\"c2\"]}").content()).contains("c2").contains("not one of the kept cells");
    }

    @Test
    void readResultsStopsAtItsLimitAndNamesTheRest() throws Exception {
        for (int i = 1; i <= 15; i++) {
            ran("x" + i);
            shows("view-" + i, "y ".repeat(3_900));
        }

        JsonNode answer = JSON.readTree(call("read_results", "{}").content());

        int shown = answer.path("results").size();
        assertThat(shown).isBetween(1, 14);
        assertThat(answer.path("not_shown_ask_again_with_cell_ids")).hasSize(15 - shown);
        assertThat(answer.toString().length()).isLessThan(ReportTools.MAX_RESULT_CHARS + 1_000);
    }

    @Test
    void sectionsCanArriveOverSeveralCalls() {
        ran("a");
        savedAllButResults();
        assertThat(save("{\"sections\":[" + cells("c1") + "," + text("methods", "new methods") + "]}").error()).isFalse();

        ReportDraft draft = log().report().orElseThrow();
        assertThat(draft.title()).isEqualTo("T");
        assertThat(draft.sections().keySet())
            .containsExactly(Section.INTRODUCTION, Section.METHODS, Section.RESULTS, Section.DISCUSSION, Section.CONCLUSION);
        assertThat(draft.sections().get(Section.METHODS)).containsExactly(new ReportDraft.Text("new methods"));
        assertThat(log().readyReport()).isEmpty();
    }

    @Test
    void theFirstCallNeedsATitle() {
        assertThat(save("{\"sections\":[" + text("methods", "m") + "]}").content()).contains("needs a title");
    }

    @Test
    void doneNeedsTheFiveMainSections() {
        ran("a");

        ToolResult result = save("{\"title\":\"T\",\"sections\":[" + cells("c1") + "," + text("methods", "m") + "],\"done\":true}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("write introduction, discussion, conclusion").doesNotContain("references");
        assertThat(log().report().orElseThrow().sections()).as("what it did bring is kept").hasSize(2);
        assertThat(workbench.replays).isEmpty();
    }

    @Test
    void doneNeedsAtLeastOneCell() {
        savedAllButResults();

        assertThat(save("{\"sections\":[" + text("results", "r") + "],\"done\":true}").content()).contains("shows no results");
    }

    @Test
    void aCellThatIsNotKeptOrIsThereTwiceIsRefused() {
        workbench.outcomes.add(CellOutcome.ERRORED);
        ran("a");
        ran("b");
        ran("c");
        log().drop("c3");

        for (String id : List.of("c1", "c3", "c99")) {
            assertThat(save(report("T", cells(id))).content()).contains("Cell " + id + " is not one of the kept cells");
        }
        assertThat(save(report("T", cells("c2", "c2"))).content()).contains("Cell c2 is in the report twice");
        assertThat(log().report()).isEmpty();
    }

    @Test
    void doneReplaysTheReportsCellsInOrder() {
        ran("a");
        ran("b");
        ran("c");
        savedAllButResults();
        int before = state.codeRuns;

        ToolResult result = save("{\"sections\":[" + cells("c3", "c1") + "],\"done\":true}");

        assertThat(result.error()).isFalse();
        assertThat(workbench.replays.getFirst()).extracting(ReplayCell::code).containsExactly("c", "a");
        assertThat(state.codeRuns).isEqualTo(before + 1);
        assertThat(log().readyReport().orElseThrow().reproduced()).isTrue();
        assertThat(log().reproduced()).as("the code download's own verdict").isFalse();
    }

    @Test
    void aCheckedReportsCellsCannotBeChangedInTheSameMessage() {
        ran("a");
        ran("b");
        savedAllButResults();
        assertThat(save("{\"sections\":[" + cells("c1") + "],\"done\":true}").error()).isFalse();

        String again = "{\"language\":\"python\",\"code\":\"a2\",\"replaces\":[\"c1\"]}";
        assertThat(call("run_code", again).content()).isEqualTo(WorkbenchTools.REPORT_CHECKED_RESULT);
        assertThat(call("drop_cell", "{\"cell_id\":\"c1\"}").content()).isEqualTo(WorkbenchTools.REPORT_CHECKED_RESULT);
        assertThat(log().readyReport()).isPresent();

        assertThat(call("drop_cell", "{\"cell_id\":\"c2\"}").error()).as("a cell the report does not use").isFalse();
        assertThat(log().readyReport()).isPresent();
    }

    @Test
    void aReportsCellsCanBeFixedWhenTheCheckDidNotMatch() {
        ran("a");
        savedAllButResults();
        workbench.nextReplay = new ReplayResult(List.of(new OutputHashes("x", "y")), List.of(CellOutcome.SUCCEEDED));
        save("{\"sections\":[" + cells("c1") + "],\"done\":true}");

        ran("a2", "c1");
    }

    @Test
    void aMismatchStillSavesTheReportButNotAsReproduced() {
        ran("a");
        savedAllButResults();
        workbench.nextReplay = new ReplayResult(List.of(new OutputHashes("x", "y")), List.of(CellOutcome.SUCCEEDED));

        ToolResult result = save("{\"sections\":[" + cells("c1") + "],\"done\":true}");

        assertThat(result.content()).contains("c1").contains("save_report").doesNotContain("save_notebook");
        assertThat(log().readyReport().orElseThrow().reproduced()).isFalse();
    }

    @Test
    void referencesAreRefusedWithoutAnAttachedPaper() {
        assertThat(save(report("T", text("references", "Smith 2020"))).content())
            .isEqualTo("There is no attached paper, so leave the references section out. The researcher fills it in.");

        state.paper = new Paper("paper-1", new PaperText(List.of("text")));
        assertThat(save(report("T", text("references", "Smith 2020"))).error()).isFalse();
    }

    @Test
    void withAnAttachedPaperDoneNeedsTheReferences() {
        ran("a");
        state.paper = new Paper("paper-1", new PaperText(List.of("text")));

        savedAllButResults();
        assertThat(save("{\"sections\":[" + text("results", "r") + "]}").content()).contains("\"still_to_write\":[\"references\"]");
        assertThat(save("{\"sections\":[" + cells("c1") + "],\"done\":true}").content()).isEqualTo(ReportTools.CITE_PAPER);
        assertThat(log().readyReport()).isEmpty();

        assertThat(save("{\"sections\":[" + text("references", "Smith 2020") + "],\"done\":true}").error()).isFalse();
        assertThat(log().readyReport()).isPresent();
    }

    @Test
    void textThatLoadsSomethingIsRefused() {
        ran("a");
        for (String bad : List.of("see ![x](https://e.test/a.png)", "<img src=x>", "<script>", "</div>", "<!-- x -->", "![x][ref]")) {
            assertThat(save(report("T", text("methods", bad))).content()).as(bad).isEqualTo(ReportTools.NO_LOADING_MARKUP);
            String caption = "{\"section\":\"results\",\"items\":[{\"cell_id\":\"c1\",\"caption\":\"" + bad + "\"}]}";
            assertThat(save(report("T", caption)).content()).as(bad).isEqualTo(ReportTools.NO_LOADING_MARKUP);
        }
        assertThat(save(report("<img src=x>", text("methods", "m"))).content()).isEqualTo(ReportTools.NO_LOADING_MARKUP);
        assertThat(save(report("T", text("results", "p < 0.05, n<30"))).error()).isFalse();
    }

    @Test
    void headingsAboveLevelThreeAreRefused() {
        assertThat(save(report("T", text("methods", "a\n## Data"))).content()).contains("Use ### or smaller");
        assertThat(save(report("T", text("methods", "### Data\n#hashtag"))).error()).isFalse();
        assertThat(save(report("T", text("methods", "x".repeat(20_001)))).content()).contains("at most 20000 characters");
    }

    @Test
    void withTheSwitchOffNeitherToolExists() {
        on = false;

        assertThat(call("read_results", "{}").content()).isEqualTo("Unknown tool: read_results");
        assertThat(save(report("T", text("methods", "m"))).content()).isEqualTo("Unknown tool: save_report");
    }

    @Test
    void doneAsksOnceAboutNumbersInTheResultsThatNoCellShowed() {
        ran("a");
        shows("view-1", "Mean = 46.0, SD = 20.2");
        savedAllButResults();
        String results = "{\"section\":\"results\",\"items\":[{\"markdown\":\"Mean 46.0 (SD 17.0)\"},{\"cell_id\":\"c1\"}]}";

        ToolResult first = save("{\"sections\":[" + results + "],\"done\":true}");

        assertThat(first.error()).isTrue();
        assertThat(first.content()).contains("17.0").contains("read_results").doesNotContain("46.0").doesNotContain("20.2");
        assertThat(workbench.replays).isEmpty();
        assertThat(log().readyReport()).isEmpty();
        assertThat(save("{\"done\":true}").error()).as("a figure worked out from others is allowed").isFalse();
        assertThat(log().readyReport()).isPresent();
    }

    @Test
    void doneDoesNotAskWhenACellsResultsAreGone() {
        ran("a");
        savedAllButResults();
        String results = "{\"section\":\"results\",\"items\":[{\"markdown\":\"SD 17.0\"},{\"cell_id\":\"c1\"}]}";

        assertThat(save("{\"sections\":[" + results + "],\"done\":true}").error()).isFalse();
    }

}
