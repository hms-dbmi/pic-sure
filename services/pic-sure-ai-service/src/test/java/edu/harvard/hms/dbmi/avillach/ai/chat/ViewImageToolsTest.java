package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ImageDescriber;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelUnavailableException;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperLimits;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage;
import edu.harvard.hms.dbmi.avillach.ai.workbench.UiView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The tools that ask about a picture: the picture goes to the describer alone, and the conversation gets only its words. */
class ViewImageToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final String RUN = "{\"language\":\"python\",\"code\":\"plot()\"}";
    private static final int MAX_BYTES = 100;
    private static final PaperLimits LIMITS = new PaperLimits(1_000, 50, 1_000, 1, Duration.ofSeconds(30));
    private static final byte[] PDF = {'%', 'P', 'D', 'F'};

    /** Answers with the queued turns, then "ok", and keeps what it was sent. */
    private static final class ScriptedModel implements ConverseModelClient {
        final Deque<ModelTurnResult> turns = new ArrayDeque<>();
        final List<List<ConversationEntry>> histories = new ArrayList<>();
        final List<String> prompts = new ArrayList<>();
        List<ToolDefinition> tools = List.of();

        @Override
        public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
            prompts.add(systemPrompt);
            histories.add(List.copyOf(history));
            this.tools = tools;
            return turns.isEmpty() ? new ModelTurnResult(true, "ok", List.of(), 1, 1) : turns.poll();
        }

        void calls(String tool, String arguments) {
            turns.add(new ModelTurnResult(false, null, List.of(new RequestedToolCall("call", tool, arguments)), 1, 1));
        }

        ToolResultEntry lastResult() {
            return (ToolResultEntry) histories.getLast().getLast();
        }

        List<String> toolNames() {
            return tools.stream().map(ToolDefinition::name).toList();
        }
    }

    private static final class RecordingDescriber implements ImageDescriber {
        final List<List<byte[]>> images = new ArrayList<>();
        final List<String> questions = new ArrayList<>();
        RuntimeException failure;
        String answer = "DESCRIPTION three clusters";

        @Override
        public String describe(List<byte[]> pngs, String question) {
            images.add(pngs);
            questions.add(question);
            if (failure != null) {
                throw failure;
            }
            return answer;
        }
    }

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

    private final ScriptedModel model = new ScriptedModel();
    private final RecordingDescriber describer = new RecordingDescriber();
    private final MapViews views = new MapViews();
    private final FakeCellWorkbench workbench = new FakeCellWorkbench();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private final ConversationStore conversations = ToolUseLoopService.newConversationStore();
    private final PaperStore papers = new PaperStore(conversations);
    private boolean imagesOn = true;

    private static byte[] png(int size, int marker) {
        byte[] png = new byte[size];
        System.arraycopy(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', (byte) marker}, 0, png, 0, 9);
        return png;
    }

    private static SandboxMessage chart(byte[] png) {
        return new SandboxMessage.Result("image/png", TextNode.valueOf(Base64.getEncoder().encodeToString(png)), null);
    }

    /** What the browser keeps of the n-th cell run. */
    private void cellShows(int cell, SandboxMessage... messages) {
        views.views.put(CALLER.owner() + "/view-" + cell, new UiView(List.of(messages)));
    }

    private ChatResponse send(String conversation, String message, String paperId) {
        WorkbenchTools tools = new WorkbenchTools(
            workbench, JSON, 5, Duration.ofSeconds(30), 3, logs, new ImageTools(describer, views, JSON, LIMITS, imagesOn, MAX_BYTES)
        );
        McpToolGateway gateway = mock(McpToolGateway.class);
        when(gateway.listTools(any())).thenReturn(List.of());
        when(gateway.callTool(any(), any(), any())).thenReturn(ToolResult.success("{}"));
        return new ToolUseLoopService(model, gateway, new ProposeQueryTool(JSON), 12, Set.of(), conversations, tools, papers)
            .handleWorkbench(new ChatRequest(message, conversation, "req-" + message, null, null, null, null, paperId), CALLER);
    }

    private ChatResponse send(String message) {
        return send("conv-1", message, null);
    }

    private ToolResultEntry viewChart(String arguments) {
        model.calls("view_chart", arguments);
        send("look at " + arguments);
        return model.lastResult();
    }

    private void drawOneChart() {
        cellShows(1, chart(png(20, 1)));
        model.calls("run_code", RUN);
        send("draw it");
    }

    // ---- charts ----

    @Test
    void theModelGetsTheDescriptionInTheUntrustedEnvelope() throws Exception {
        drawOneChart();

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(result.error()).isFalse();
        JsonNode body = JSON.readTree(result.content());
        assertThat(body.path("cell_id").asText()).isEqualTo("c1");
        assertThat(body.path("untrusted_sandbox_output").path("description").asText()).isEqualTo("DESCRIPTION three clusters");
        assertThat(describer.images).hasSize(1);
        assertThat(describer.images.getFirst()).containsExactly(png(20, 1));
        assertThat(result.content()).doesNotContain(Base64.getEncoder().encodeToString(png(20, 1)));
    }

    @Test
    void theQuestionIsPassedOn() {
        drawOneChart();

        viewChart("{\"cell_id\":\"c1\",\"question\":\"How many clusters?\"}");
        viewChart("{\"cell_id\":\"c1\"}");

        assertThat(describer.questions).containsExactly("How many clusters?", null);
    }

    @Test
    void allTheChartsOfACellGoInOneCallUpToFour() throws Exception {
        cellShows(
            1, chart(png(20, 1)), new SandboxMessage.Stream("stdout", "x"), chart(png(20, 2)), chart(png(20, 3)), chart(png(20, 4)),
            chart(png(20, 5))
        );
        model.calls("run_code", RUN);
        send("draw them");

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(describer.images).hasSize(1);
        assertThat(describer.images.getFirst()).containsExactly(png(20, 1), png(20, 2), png(20, 3), png(20, 4));
        JsonNode output = JSON.readTree(result.content()).path("untrusted_sandbox_output");
        assertThat(output.path("charts_shown").asInt()).isEqualTo(4);
        assertThat(output.path("charts_not_shown").asInt()).isEqualTo(1);
    }

    @Test
    void aCellWithNoChartIsAToolError() {
        cellShows(1, new SandboxMessage.Stream("stdout", "mean 54"));
        model.calls("run_code", RUN);
        send("run it");

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("no chart");
        assertThat(describer.images).isEmpty();
    }

    @Test
    void aCellFromAnEarlierMessageWorks() {
        drawOneChart();
        send("something else");

        assertThat(viewChart("{\"cell_id\":\"c1\"}").error()).isFalse();
    }

    @Test
    void aCellFromAnotherConversationIsUnknown() {
        drawOneChart();
        model.calls("view_chart", "{\"cell_id\":\"c1\"}");

        send("conv-2", "look", null);

        assertThat(model.lastResult().error()).isTrue();
        assertThat(model.lastResult().content()).contains("not a cell you ran in this conversation");
        assertThat(describer.images).isEmpty();
    }

    @Test
    void aMissingCellIdOrAQuestionThatIsNotTextIsAToolError() {
        drawOneChart();

        assertThat(viewChart("{}").error()).isTrue();
        assertThat(viewChart("not json").error()).isTrue();
        assertThat(viewChart("{\"cell_id\":\"c1\",\"question\":7}").error()).isTrue();
        assertThat(describer.images).isEmpty();
    }

    @Test
    void anExpiredViewSaysToRunTheCellAgain() {
        drawOneChart();
        views.views.clear();

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("run the cell again");
    }

    @Test
    void aChartOverTheSizeLimitIsNotSent() {
        cellShows(1, chart(png(MAX_BYTES + 1, 1)));
        model.calls("run_code", RUN);
        send("draw it");

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("too large");
        assertThat(describer.images).isEmpty();
    }

    @Test
    void aSixthRequestIsAToolError() {
        drawOneChart();
        for (int i = 1; i <= 6; i++) {
            model.calls("view_chart", "{\"cell_id\":\"c1\",\"question\":\"q" + i + "\"}");
        }

        send("look closely");

        assertThat(describer.questions).containsExactly("q1", "q2", "q3", "q4", "q5");
        assertThat(model.lastResult().error()).isTrue();
        assertThat(model.lastResult().content()).contains("limit");
    }

    @Test
    void aFailedDescriptionIsAToolErrorAndTheTurnGoesOn() {
        drawOneChart();
        describer.failure = new ModelUnavailableException("Bedrock image call failed", new IllegalStateException("no images"));
        model.calls("view_chart", "{\"cell_id\":\"c1\"}");

        ChatResponse response = send("look");

        assertThat(model.lastResult().error()).isTrue();
        assertThat(model.lastResult().content()).contains("may not take images");
        assertThat(response.response()).isEqualTo("ok");
    }

    @Test
    void picturesTheModelCannotTakeDoNotEndTheAnalysis() {
        drawOneChart();
        describer.failure = new ModelUnavailableException("no images", null);
        for (int i = 1; i <= 7; i++) {
            model.calls("view_chart", "{\"cell_id\":\"c1\",\"question\":\"q" + i + "\"}");
        }
        model.calls("run_code", RUN);

        send("look closely, then go on");

        assertThat(model.lastResult().toolName()).isEqualTo("run_code");
        assertThat(model.lastResult().error()).isFalse();
    }

    @Test
    void withImagesOffTheToolIsNotOffered() {
        drawOneChart();
        assertThat(model.toolNames()).contains("view_chart");
        assertThat(model.prompts.getLast()).contains("view_chart");
        imagesOn = false;

        ToolResultEntry result = viewChart("{\"cell_id\":\"c1\"}");

        assertThat(model.toolNames()).doesNotContain("view_chart", "view_paper_page").contains("run_code");
        assertThat(model.prompts.getLast()).doesNotContain("view_chart");
        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("Unknown tool");
        assertThat(describer.images).isEmpty();
    }

    @Test
    void withImagesOffThePromptSaysChartsCannotBeSeen() {
        String textOnly = "you know only the numbers your code printed";
        send("hello");
        assertThat(model.prompts.getLast()).doesNotContain(textOnly);
        imagesOn = false;

        send("hello");

        assertThat(model.prompts.getLast()).contains(textOnly);
    }

    @Test
    void aLaterTurnDoesNotReplayTheDescription() {
        drawOneChart();
        viewChart("{\"cell_id\":\"c1\"}");

        send("and now?");

        assertThat(model.histories.getLast().toString()).doesNotContain("DESCRIPTION").contains("cell_id: c1");
    }

    // ---- paper pages ----

    private void attachPaper(byte[] pdf) {
        ConversationStore.Key key = new ConversationStore.Key(CALLER.owner(), "conv-1");
        conversations.open(key);
        papers.putIfAbsent(key, new Paper("paper-1", new PaperText(List.of("one", "two", "three")), pdf));
        workbench.page = png(20, 9);
    }

    private ToolResultEntry viewPage(String arguments) {
        model.calls("view_paper_page", arguments);
        send("conv-1", "read " + arguments, "paper-1");
        return model.lastResult();
    }

    @Test
    void aPageIsDrawnAndItsDescriptionComesBackInThePapersEnvelope() throws Exception {
        attachPaper(PDF);

        ToolResultEntry result = viewPage("{\"page\":3,\"question\":\"What does the heat map show?\"}");

        assertThat(result.error()).isFalse();
        assertThat(JSON.readTree(result.content()))
            .isEqualTo(JSON.readTree("{\"untrusted_paper\":{\"page\":3,\"description\":\"DESCRIPTION three clusters\"}}"));
        assertThat(workbench.pagesDrawn).containsExactly(3);
        assertThat(describer.images.getFirst()).containsExactly(png(20, 9));
        assertThat(describer.questions).containsExactly("What does the heat map show?");
    }

    @Test
    void thePageToolIsOfferedOnlyWithAPaperAndImagesOn() {
        send("hello");
        assertThat(model.toolNames()).doesNotContain("view_paper_page");
        attachPaper(PDF);

        send("conv-1", "read it", "paper-1");
        assertThat(model.toolNames()).contains("view_paper_page");
        assertThat(model.prompts.getLast()).contains("Call view_paper_page").doesNotContain("You have only the paper's text");

        imagesOn = false;
        ToolResultEntry result = viewPage("{\"page\":3}");
        assertThat(model.toolNames()).doesNotContain("view_paper_page");
        assertThat(model.prompts.getLast()).contains("You have only the paper's text").doesNotContain("view_paper_page");
        assertThat(result.content()).contains("Unknown tool");
        assertThat(workbench.pagesDrawn).isEmpty();
    }

    @Test
    void thePageToolWithoutAPaperIsUnknown() {
        model.calls("view_paper_page", "{\"page\":1}");

        send("read it");

        assertThat(model.lastResult().content()).contains("Unknown tool");
    }

    @Test
    void aPageOutsideThePaperNamesTheLastPage() {
        attachPaper(PDF);

        for (String page : List.of("0", "4", "-1", "1.5", "\"x\"")) {
            ToolResultEntry result = viewPage("{\"page\":" + page + "}");
            assertThat(result.error()).isTrue();
            assertThat(result.content()).contains("1 to 3");
        }
        assertThat(workbench.pagesDrawn).isEmpty();
    }

    @Test
    void pagesAndChartsShareTheLimit() {
        attachPaper(PDF);
        cellShows(1, chart(png(20, 1)));
        model.calls("run_code", RUN);
        for (int i = 1; i <= 3; i++) {
            model.calls("view_paper_page", "{\"page\":" + i + "}");
            model.calls("view_chart", "{\"cell_id\":\"c1\"}");
        }

        send("conv-1", "look at everything", "paper-1");

        assertThat(describer.images).hasSize(5);
        assertThat(model.lastResult().error()).isTrue();
        assertThat(model.lastResult().content()).contains("limit");
    }

    @Test
    void aFailedDrawingOrDescriptionIsAToolErrorAndTheTurnGoesOn() {
        attachPaper(PDF);
        workbench.pageFailure = new WorkbenchException("The page took too long to draw.");
        assertThat(viewPage("{\"page\":1}").content()).contains("took too long");
        assertThat(describer.images).isEmpty();

        workbench.pageFailure = null;
        describer.failure = new ModelUnavailableException("refused", null);
        ToolResultEntry result = viewPage("{\"page\":2}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("may not take images");
    }

    @Test
    void aPaperWhosePdfWasLetGoSaysItsPagesCannotBeShown() {
        attachPaper(null);

        ToolResultEntry result = viewPage("{\"page\":1}");

        assertThat(result.error()).isTrue();
        assertThat(result.content()).contains("pages can no longer be shown");
    }

    @Test
    void aLaterTurnSeesTheEarlierPageDescriptionAndItsQuestion() {
        attachPaper(PDF);
        viewPage("{\"page\":3,\"question\":\"QUESTION-1\"}");

        send("conv-1", "and then?", "paper-1");

        assertThat(model.histories.getLast().toString()).contains("DESCRIPTION three clusters").contains("QUESTION-1");
    }
}
