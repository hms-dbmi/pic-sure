package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage;
import edu.harvard.hms.dbmi.avillach.ai.workbench.UiView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole notebook-download path with the real chat loop, tools, log and download controller, and a fake workbench: a failing cell, a
 * corrected cell that replaces it, a saved notebook, then both file formats downloaded.
 */
class NotebookDownloadFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext RESEARCHER = new CallerContext("Bearer jwt", "req-1", "user-1", "authorized");
    private static final CallerContext SOMEONE_ELSE = new CallerContext("Bearer jwt", "req-2", "user-2", "authorized");
    private static final String BAD = "df = pandas.read_csv('cohort-1.csv'\nprint(df.shape)";
    private static final String GOOD = "df = pandas.read_csv('cohort-1.csv')\nprint(df.shape)";

    private final FakeCellWorkbench workbench = new FakeCellWorkbench();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private final ConversationStore store = ToolUseLoopService.newConversationStore();
    private final ViewSink views = org.mockito.Mockito.mock(ViewSink.class);
    private final ReportTools reports = new ReportTools(
        views, new ReportOutputs(new ViewRenderer(ViewRenderer.Limits.defaults()), new ModelViewGate(ModelViewGate.Limits.defaults())),
        JSON, true
    );
    private final WorkbenchDownloadController download =
        new WorkbenchDownloadController(logs, store, org.mockito.Mockito.mock(AnalysisWorkbench.class), WorkbenchAudit.none(), reports);

    private static ModelTurnResult toolCall(String tool, String arguments) {
        return new ModelTurnResult(false, null, List.of(new RequestedToolCall("call-" + tool, tool, arguments)), 10, 5);
    }

    private static ModelTurnResult done(String text) {
        return new ModelTurnResult(true, text, List.of(), 10, 5);
    }

    private static final class ScriptedModel implements ConverseModelClient {
        private final Deque<ModelTurnResult> script = new ArrayDeque<>();
        String systemPrompt;

        ScriptedModel then(ModelTurnResult turn) {
            script.add(turn);
            return this;
        }

        @Override
        public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
            this.systemPrompt = systemPrompt;
            return script.poll();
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

    private ChatResponse turn(ScriptedModel model) {
        WorkbenchTools tools = new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, logs, reports);
        ToolUseLoopService service = new ToolUseLoopService(model, NO_GATEWAY, new ProposeQueryTool(JSON), 8, Set.of(), store, tools);
        return service.handleWorkbench(new ChatRequest("analyse", "conv-1", "req-1", null, null, null), RESEARCHER);
    }

    private static String run(String code, String... replaces) {
        var node = JSON.createObjectNode().put("language", "python").put("code", code);
        var list = node.putArray("replaces");
        for (String id : replaces) {
            list.add(id);
        }
        return node.toString();
    }

    private static String body(ResponseEntity<byte[]> response) {
        return new String(response.getBody(), StandardCharsets.UTF_8);
    }

    @Test
    void aFailedThenCorrectedAnalysisDownloadsAsOneCleanCodeOnlyNotebookMarkedReproduced() throws Exception {
        OutputHashes hashes = new OutputHashes("(1000, 3)", "no-figures");
        workbench.outcomes.add(CellOutcome.ERRORED);
        workbench.hashesToGive.add(new OutputHashes("SyntaxError", "none"));
        workbench.hashesToGive.add(hashes);
        String save = "{\"items\":[{\"markdown\":\"# Cohort size\"},{\"cell_id\":\"c2\"}]}";
        ScriptedModel model = new ScriptedModel().then(toolCall("run_code", run(BAD))).then(toolCall("run_code", run(GOOD, "c1")))
            .then(toolCall("save_notebook", save)).then(done("Saved."));

        ChatResponse response = turn(model);

        // The reply marks the failed cell as replaced by the corrected one.
        String firstCell = JSON.writeValueAsString(response.cells().get(0));
        assertTrue(firstCell.contains("replaced"), firstCell);
        assertTrue(firstCell.contains("c2"), firstCell);

        ResponseEntity<byte[]> notebook = download.download("conv-1", "ipynb", RESEARCHER);
        assertEquals(HttpStatus.OK, notebook.getStatusCode());
        assertEquals("true", notebook.getHeaders().getFirst("X-Download-Reproduced"));
        JsonNode parsed = JSON.readTree(body(notebook));
        assertEquals(4, parsed.path("nbformat").asInt());
        String text = body(notebook);
        assertTrue(text.contains("cohort-1.csv')"), "the corrected code is in the notebook");
        assertFalse(text.contains("read_csv('cohort-1.csv'\\nprint"), "the failed cell is not");
        assertTrue(text.contains("# Cohort size"));
        assertFalse(text.contains("(1000, 3)"), "no output reaches the file");
        for (JsonNode cell : parsed.path("cells")) {
            if ("code".equals(cell.path("cell_type").asText())) {
                assertEquals(0, cell.path("outputs").size());
            }
        }

        ResponseEntity<byte[]> script = download.download("conv-1", "py", RESEARCHER);
        assertEquals("true", script.getHeaders().getFirst("X-Download-Reproduced"));
        assertTrue(body(script).contains("# %%\n" + GOOD), body(script));
        assertFalse(body(script).contains("(1000, 3)"));
    }

    @Test
    void aSecondUserCannotDownloadSomeoneElsesConversation() {
        workbench.hashesToGive.add(new OutputHashes("a", "b"));
        turn(new ScriptedModel().then(toolCall("run_code", run(GOOD))).then(done("Ran.")));

        assertEquals(HttpStatus.OK, download.download("conv-1", "py", RESEARCHER).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, download.download("conv-1", "py", SOMEONE_ELSE).getStatusCode());
    }

    @Test
    void aReplayThatDoesNotMatchStillOffersTheDownloadLabelledNotReproduced() {
        workbench.hashesToGive.add(new OutputHashes("first-run", "f"));
        workbench.nextReplay = new edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayResult(
            List.of(new OutputHashes("second-run-differs", "f")), List.of(CellOutcome.SUCCEEDED)
        );
        turn(new ScriptedModel().then(toolCall("run_code", run(GOOD))).then(toolCall("save_notebook", "{}")).then(done("Saved.")));

        ResponseEntity<byte[]> file = download.download("conv-1", "py", RESEARCHER);

        assertEquals(HttpStatus.OK, file.getStatusCode());
        assertEquals("false", file.getHeaders().getFirst("X-Download-Reproduced"));
        assertTrue(body(file).contains(GOOD));
    }

    @Test
    void aDownloadWithNoReplayAtAllIsNotMarkedReproduced() {
        workbench.hashesToGive.add(new OutputHashes("a", "b"));
        turn(new ScriptedModel().then(toolCall("run_code", run(GOOD))).then(done("Ran.")));

        assertEquals("false", download.download("conv-1", "ipynb", RESEARCHER).getHeaders().getFirst("X-Download-Reproduced"));
    }

    private static SandboxMessage table(int rows, String value) {
        var body = JSON.createObjectNode();
        body.putArray("columns").addObject().put("name", "sex").put("dtype", "object");
        var data = body.putArray("rows");
        for (int i = 0; i < rows; i++) {
            data.addArray().add(value);
        }
        return new SandboxMessage.Result(ModelViewGate.TABLE_MIME, body.put("totalRows", rows), null);
    }

    @Test
    void anAnalysisWithNoPaperBecomesADraftReportWithItsSmallTablesOnly() {
        workbench.hashes = new OutputHashes("s", "f");
        UiView view = new UiView(List.of(table(2, "Female"), table(26, "CANARY-row")), "Patient ID");
        org.mockito.Mockito.when(views.get(RESEARCHER.owner(), "view-1")).thenReturn(java.util.Optional.of(view));

        assertEquals("available", turn(new ScriptedModel().then(toolCall("run_code", run(GOOD))).then(done("Two groups."))).report());

        String text = "[{\"markdown\":\"words\"}]";
        String first = "{\"title\":\"Draft\",\"sections\":[{\"section\":\"introduction\",\"items\":" + text
            + "},{\"section\":\"methods\",\"items\":" + text + "}]}";
        String second = "{\"sections\":[{\"section\":\"results\",\"items\":[{\"cell_id\":\"c1\",\"caption\":\"Table 1.\"}]},"
            + "{\"section\":\"discussion\",\"items\":" + text + "},{\"section\":\"conclusion\",\"items\":" + text + "}],\"done\":true}";
        ChatResponse written = turn(
            new ScriptedModel().then(toolCall("read_results", "{}")).then(toolCall("save_report", first))
                .then(toolCall("save_report", second)).then(done("I ran the code again and the draft report is ready."))
        );
        assertEquals("ready", written.report());
        assertEquals("I ran the code again and the draft report is ready.", written.response());

        ResponseEntity<byte[]> report = download.download("conv-1", "report", RESEARCHER);
        assertEquals("true", report.getHeaders().getFirst("X-Download-Reproduced"));
        assertTrue(body(report).contains("<td>Female</td>"));
        assertTrue(body(report).contains("Table left out: it has more than 25 rows."));
        assertTrue(body(report).contains("To be filled in by the researcher"));
        assertFalse(body(report).contains("CANARY"), "a table that is too long is not in it");
        assertFalse(body(download.download("conv-1", "ipynb", RESEARCHER)).contains("Female"), "the code download still has no output");

        ScriptedModel change = new ScriptedModel().then(toolCall("run_code", run(BAD, "c1"))).then(done("Changed."));
        ChatResponse replaced = turn(change);
        assertEquals("available", replaced.report());
        assertFalse(change.systemPrompt.contains(WorkbenchTools.REPORT_OUT_OF_DATE), "it was still current when that message began");
        ScriptedModel next = new ScriptedModel().then(done("I will write it again."));
        turn(next);
        assertTrue(next.systemPrompt.contains(WorkbenchTools.REPORT_OUT_OF_DATE));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, download.download("conv-1", "report", RESEARCHER).getStatusCode());
    }
}
