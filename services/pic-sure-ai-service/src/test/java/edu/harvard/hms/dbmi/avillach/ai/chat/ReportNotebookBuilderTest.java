package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;

import edu.harvard.hms.dbmi.avillach.ai.chat.ReportDraft.Section;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput.TableColumn;

import static org.assertj.core.api.Assertions.assertThat;

/** The draft report's file: the service's headings and notes round the model's text, with each cell's own outputs. */
class ReportNotebookBuilderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LoadedData LOAD =
        new LoadedData("cohort-1a.csv", 120, List.of("age", "a`b"), List.of("`\\sex\\` is one of: `Female`"));

    private final Map<Section, List<ReportDraft.Item>> sections = new LinkedHashMap<>();
    private final Map<String, List<CellOutput.Item>> outputs = new HashMap<>();
    private List<LoadedData> loads = List.of(LOAD);

    ReportNotebookBuilderTest() {
        for (Section section : List.of(Section.CONCLUSION, Section.DISCUSSION, Section.METHODS, Section.INTRODUCTION)) {
            sections.put(section, List.of(new ReportDraft.Text(section.key() + " text")));
        }
        sections.put(Section.RESULTS, List.of(new ReportDraft.Cell("c1", "Table 1. Ages")));
        outputs.put("c1", List.of());
    }

    private String code = "df.plot()\nshow()";

    private List<JsonNode> cells() throws Exception {
        LoggedCell cell = new LoggedCell("c1", code, CellOutcome.SUCCEEDED, List.of(), false, null, "view-1");
        byte[] file = ReportNotebookBuilder.build(new ReportDraft("My report", sections, true, true), Map.of("c1", cell), outputs, loads);
        JsonNode notebook = JSON.readTree(file);
        assertThat(notebook.path("nbformat").asInt()).isEqualTo(4);
        assertThat(notebook.path("nbformat_minor").asInt()).isEqualTo(5);
        List<JsonNode> cells = new ArrayList<>();
        notebook.path("cells").forEach(cells::add);
        return cells;
    }

    private static String joined(JsonNode lines) {
        StringBuilder text = new StringBuilder();
        lines.forEach(line -> text.append(line.asText()));
        return text.toString();
    }

    private List<String> texts() throws Exception {
        return cells().stream().map(cell -> joined(cell.path("source"))).toList();
    }

    private JsonNode codeCell() throws Exception {
        return cells().stream().filter(cell -> "code".equals(cell.path("cell_type").asText())).findFirst().orElseThrow();
    }

    @Test
    void sectionsComeInPaperOrder() throws Exception {
        assertThat(texts().stream().filter(text -> text.startsWith("## ")))
            .containsExactly("## Introduction", "## Methods", "## Results", "## Discussion", "## Conclusion", "## References");
    }

    @Test
    void theDraftNoteComesRightAfterTheTitle() throws Exception {
        assertThat(texts().get(0)).isEqualTo("# My report");
        assertThat(texts().get(1)).startsWith(
            "**AI-written draft for judging feasibility. Not a finished paper.** Check every number and claim against the tables, charts "
                + "and code before using it.\n\n**This file contains results.** Share it only as the rules for this data allow. It may show "
                + "small groups or individual points on a chart.\n\n" + DownloadHeader.REPRODUCED
        ).contains(DownloadHeader.RUN_IT).endsWith("- `cohort-1a.csv`");
    }

    @Test
    void aReportWhoseCheckFailedSaysThatItWasChecked() throws Exception {
        byte[] file = ReportNotebookBuilder.build(new ReportDraft("My report", Map.of(), true, false), Map.of(), Map.of(), loads);

        assertThat(new String(file, java.nio.charset.StandardCharsets.UTF_8)).contains(ReportNotebookBuilder.NOT_CONFIRMED)
            .doesNotContain(DownloadHeader.NOT_REPRODUCED);
    }

    @Test
    void methodsStartsWithTheDataBlock() throws Exception {
        List<String> texts = texts();
        int methods = texts.indexOf("## Methods");
        assertThat(texts.get(methods + 1)).isEqualTo(
            "### Data\n\n`cohort-1a.csv`\n\n- Rows: 120\n- Variables: `age`, `` a`b ``\n- Filters:\n    - `\\sex\\` is one of: `Female`"
        );
        assertThat(texts.get(methods + 2)).isEqualTo("methods text");

        loads = List.of(new LoadedData("cohort-2.csv", -1, List.of("age"), List.of()), new LoadedData("../x", 1, List.of("no"), List.of()));
        assertThat(texts().get(methods + 1))
            .isEqualTo("### Data\n\n`cohort-2.csv`\n\n- Rows: not recorded\n- Variables: `age`\n- No filters");
    }

    @Test
    void onlyTheFilesTheReportsCodeReadsAreListed() throws Exception {
        loads = List.of(
            new LoadedData("cohort-1a.csv", 8487, List.of("age"), List.of()),
            new LoadedData("cohort-2b.csv", 4964, List.of("age"), List.of())
        );
        code = "df = pd.read_csv('cohort-2b.csv')";

        assertThat(String.join("\n", texts())).doesNotContain("cohort-1a.csv").contains("- Rows: 4964");
        assertThat(texts().get(1)).endsWith("- `cohort-2b.csv`");
    }

    @Test
    void aCellCarriesItsOriginalOutputs() throws Exception {
        outputs.put(
            "c1",
            List.of(
                new CellOutput.TextItem("stdout", "n = 3\n", null), new CellOutput.FigureItem("iVBORw0KGgo=", "Ages"),
                new CellOutput.TableItem(
                    List.of(new TableColumn("sex", "object"), new TableColumn("n", "int64")),
                    List.of(List.of(TextNode.valueOf("Female"), IntNode.valueOf(3)), List.of(NullNode.instance, IntNode.valueOf(1))), 2,
                    false
                ), new CellOutput.TextItem(null, "44.2", null)
            )
        );

        JsonNode cell = codeCell();

        assertThat(joined(cell.path("source"))).isEqualTo("df.plot()\nshow()");
        assertThat(cell.path("metadata").path("jupyter").path("source_hidden").asBoolean()).isTrue();
        assertThat(cell.path("execution_count").isNull()).isTrue();
        JsonNode shown = cell.path("outputs");
        assertThat(shown.findValuesAsText("output_type")).containsExactly("stream", "display_data", "display_data", "display_data");
        assertThat(shown.get(0).path("name").asText()).isEqualTo("stdout");
        assertThat(joined(shown.get(0).path("text"))).isEqualTo("n = 3\n");
        assertThat(shown.get(1).path("data").path("image/png").asText()).isEqualTo("iVBORw0KGgo=");
        assertThat(shown.get(1).path("metadata").isObject()).isTrue();
        assertThat(joined(shown.get(2).path("data").path("text/html"))).contains("<th>sex</th><th>n</th>")
            .contains("<td>Female</td><td>3</td>").contains("<td></td><td>1</td>");
        assertThat(joined(shown.get(2).path("data").path("text/plain"))).isEqualTo("sex\tn\nFemale\t3\n\t1");
        assertThat(joined(shown.get(3).path("data").path("text/plain"))).isEqualTo("44.2");
        List<String> texts = texts();
        assertThat(texts.get(texts.indexOf("df.plot()\nshow()") + 1)).isEqualTo("Table 1. Ages");
    }

    @Test
    void tableTextIsEscaped() throws Exception {
        String script = "<script>\"x\"</script>";
        outputs.put(
            "c1",
            List.of(
                new CellOutput.TableItem(List.of(new TableColumn(script, "object")), List.of(List.of(TextNode.valueOf(script))), 1, false)
            )
        );

        String html = joined(codeCell().path("outputs").get(0).path("data").path("text/html"));

        assertThat(html).doesNotContain("<script").contains("<th>&lt;script&gt;").contains("<td>&lt;script&gt;");
    }

    @Test
    void aLeftOutItemAndLostResultsSaySo() throws Exception {
        outputs.put("c1", List.of(new CellOutput.WithheldItem("table", "Table left out: why.")));
        assertThat(joined(codeCell().path("outputs").get(0).path("data").path("text/plain"))).isEqualTo("Table left out: why.");

        outputs.clear();
        assertThat(joined(codeCell().path("outputs").get(0).path("data").path("text/plain")))
            .isEqualTo("The results of this step are no longer available. Run the cell to make them again.");
    }

    @Test
    void withNoPaperReferencesAreLeftToFillIn() throws Exception {
        assertThat(texts().getLast()).isEqualTo("_To be filled in by the researcher._\n\n**Data citation:** _to be added._");
    }

    @Test
    void withAPaperTheCitationIsMarkedForChecking() throws Exception {
        sections.put(Section.REFERENCES, List.of(new ReportDraft.Text("Smith 2020")));

        List<String> texts = texts();
        assertThat(texts.subList(texts.size() - 3, texts.size())).containsExactly(
            "## References", "Smith 2020",
            "_Written by the assistant from the attached paper. Check this citation._\n\n**Data citation:** _to be added._"
        );
    }

    @Test
    void everyCellHasItsOwnIdAndOnlyCodeHasOutputs() throws Exception {
        Set<String> ids = new HashSet<>();
        for (JsonNode cell : cells()) {
            assertThat(ids.add(cell.path("id").asText())).isTrue();
            assertThat(cell.path("metadata").isObject()).isTrue();
            assertThat(cell.has("outputs")).isEqualTo("code".equals(cell.path("cell_type").asText()));
        }
    }

    @Test
    void theNoteNamesNumbersInTheResultsThatNoShownResultHas() throws Exception {
        sections.put(Section.RESULTS, List.of(new ReportDraft.Text("Mean 46.0 (SD 17.0)"), new ReportDraft.Cell("c1", "Mean 46.0")));
        outputs.put("c1", List.of(new CellOutput.TextItem("stdout", "Mean = 46.0, SD = 20.2", null)));

        assertThat(texts().get(1)).contains(ReportNotebookBuilder.NOT_SHOWN + "17.0.").doesNotContain("46.0");
    }

    @Test
    void theNoteNamesNoNumbersWhenAllAreShownOrTheResultsAreGone() throws Exception {
        sections.put(Section.RESULTS, List.of(new ReportDraft.Text("Mean 46.0"), new ReportDraft.Cell("c1", null)));
        outputs.put("c1", List.of(new CellOutput.TextItem("stdout", "Mean = 46.0", null)));
        assertThat(texts().get(1)).doesNotContain(ReportNotebookBuilder.NOT_SHOWN);

        outputs.clear();
        assertThat(texts().get(1)).doesNotContain(ReportNotebookBuilder.NOT_SHOWN);
    }

}
