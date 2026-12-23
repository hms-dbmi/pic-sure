package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotebookBuilderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OutputHashes CANARY_HASHES = new OutputHashes("CANARY-strict-hash", "CANARY-figure-hash");

    private static LoggedCell cell(String id, String code, CellOutcome outcome, String... replaces) {
        return new LoggedCell(id, code, outcome, List.of(replaces), false, CANARY_HASHES, null);
    }

    private static Map<String, LoggedCell> byId(LoggedCell... cells) {
        Map<String, LoggedCell> map = new LinkedHashMap<>();
        for (LoggedCell cell : cells) {
            map.put(cell.cellId(), cell);
        }
        return map;
    }

    private static JsonNode notebook(byte[] bytes) throws Exception {
        return JSON.readTree(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String joined(JsonNode cell) {
        StringBuilder text = new StringBuilder();
        cell.path("source").forEach(line -> text.append(line.asText()));
        return text.toString();
    }

    private static List<JsonNode> codeCells(JsonNode notebook) {
        List<JsonNode> cells = new java.util.ArrayList<>();
        notebook.path("cells").forEach(cell -> {
            if ("code".equals(cell.path("cell_type").asText())) {
                cells.add(cell);
            }
        });
        return cells;
    }

    private static byte[] built(List<NotebookItem> items, Map<String, LoggedCell> cells, List<String> files) {
        return NotebookBuilder.build(items, cells, files, false);
    }

    @Test
    void theHeaderSaysAVariantsFileIsNotAPlainExport() throws Exception {
        LoggedCell one = cell("c1", "x = 1", CellOutcome.SUCCEEDED);
        List<NotebookItem> layout = NotebookItem.defaultLayout(List.of(one));

        String text = joined(notebook(built(layout, byId(one), List.of("cohort-1a.csv", "variants-2b.csv"))).path("cells").get(0));

        assertTrue(text.indexOf("cohort-1a.csv") < text.indexOf(DownloadHeader.VARIANTS), text);
        assertTrue(text.indexOf(DownloadHeader.VARIANTS) < text.indexOf("variants-2b.csv"), text);
    }

    @Test
    void theHeaderSaysWhetherTheCodeWasReproduced() throws Exception {
        LoggedCell one = cell("c1", "x = 1", CellOutcome.SUCCEEDED);
        List<NotebookItem> layout = NotebookItem.defaultLayout(List.of(one));

        String matched = notebook(NotebookBuilder.build(layout, byId(one), List.of(), true)).path("cells").get(0).path("source").toString();
        String unchecked =
            notebook(NotebookBuilder.build(layout, byId(one), List.of(), false)).path("cells").get(0).path("source").toString();

        assertTrue(matched.contains(DownloadHeader.REPRODUCED), matched);
        assertFalse(matched.contains(DownloadHeader.NOT_REPRODUCED), matched);
        assertTrue(unchecked.contains(DownloadHeader.NOT_REPRODUCED), unchecked);
        assertFalse(unchecked.contains(DownloadHeader.REPRODUCED), unchecked);
    }

    @Test
    void theFileHoldsNoCanaryAndEveryCodeCellHasEmptyOutputsAndNullExecutionCount() throws Exception {
        LoggedCell one = cell("c1", "print(df.age.mean())", CellOutcome.SUCCEEDED);
        LoggedCell two = cell("c2", "df.plot()", CellOutcome.SUCCEEDED);

        byte[] bytes = built(NotebookItem.defaultLayout(List.of(one, two)), byId(one, two), List.of("q1.csv"));

        assertFalse(new String(bytes, StandardCharsets.UTF_8).contains("CANARY"));
        for (JsonNode code : codeCells(notebook(bytes))) {
            assertTrue(code.path("outputs").isArray() && code.path("outputs").isEmpty(), code.toString());
            assertTrue(code.has("execution_count") && code.path("execution_count").isNull(), code.toString());
        }
    }

    @Test
    void theNotebookHasTheNbformat4Point5Shape() throws Exception {
        LoggedCell one = cell("c1", "x = 1", CellOutcome.SUCCEEDED);

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(List.of(one)), byId(one), List.of("q1.csv")));

        assertEquals(4, notebook.path("nbformat").asInt());
        assertEquals(5, notebook.path("nbformat_minor").asInt());
        assertEquals("python3", notebook.path("metadata").path("kernelspec").path("name").asText());
        assertEquals("python", notebook.path("metadata").path("language_info").path("name").asText());
        Set<String> ids = new HashSet<>();
        for (JsonNode cell : notebook.path("cells")) {
            assertTrue(Set.of("code", "markdown").contains(cell.path("cell_type").asText()), cell.toString());
            assertTrue(cell.path("id").asText().matches("[a-zA-Z0-9_-]{1,64}"), cell.toString());
            assertTrue(ids.add(cell.path("id").asText()), "cell ids are unique");
            assertTrue(cell.path("metadata").isObject(), cell.toString());
            assertTrue(cell.path("source").isArray(), cell.toString());
            cell.path("source").forEach(line -> assertTrue(line.isTextual()));
            if (cell.path("cell_type").asText().equals("code")) {
                assertTrue(cell.has("outputs") && cell.has("execution_count"), cell.toString());
            } else {
                assertFalse(cell.has("outputs") || cell.has("execution_count"), "markdown cells carry neither");
            }
        }
    }

    @Test
    void keptCellsAreInRunOrderAfterTheHeader() throws Exception {
        LoggedCell one = cell("c1", "first", CellOutcome.SUCCEEDED);
        LoggedCell two = cell("c2", "second", CellOutcome.SUCCEEDED);
        LoggedCell three = cell("c3", "third", CellOutcome.SUCCEEDED);

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(List.of(one, two, three)), byId(one, two, three), List.of("q1.csv")));

        assertEquals("markdown", notebook.path("cells").get(0).path("cell_type").asText(), "the header comes first");
        assertEquals(List.of("first", "second", "third"), codeCells(notebook).stream().map(NotebookBuilderTest::joined).toList());
    }

    @Test
    void markdownItemsBecomeMarkdownCellsBetweenTheCodeTheModelChose() throws Exception {
        LoggedCell one = cell("c1", "first", CellOutcome.SUCCEEDED);
        LoggedCell two = cell("c2", "second", CellOutcome.SUCCEEDED);
        List<NotebookItem> items =
            List.of(new NotebookItem.Markdown("# Age"), new NotebookItem.CellRef("c2"), new NotebookItem.Markdown("Done"));

        JsonNode notebook = notebook(built(items, byId(one, two), List.of()));

        List<String> kinds = new java.util.ArrayList<>();
        notebook.path("cells").forEach(cell -> kinds.add(cell.path("cell_type").asText() + ":" + joined(cell)));
        assertTrue(kinds.contains("markdown:# Age"), kinds.toString());
        assertTrue(kinds.contains("code:second"), kinds.toString());
        assertTrue(kinds.contains("markdown:Done"), kinds.toString());
        assertFalse(kinds.contains("code:first"), "only the listed cells are in the file");
        assertTrue(
            kinds.indexOf("markdown:# Age") < kinds.indexOf("code:second") && kinds.indexOf("code:second") < kinds.indexOf("markdown:Done")
        );
    }

    @Test
    void failedDroppedAndReplacedCellsNeverAppearAndAReplacementAppearsOnce() throws Exception {
        CellLog log = new CellLog();
        log.append(cell("c1", "bad version", CellOutcome.ERRORED));
        log.append(cell("c2", "good version", CellOutcome.SUCCEEDED, "c1"));
        log.append(cell("c3", "scratch work", CellOutcome.SUCCEEDED));
        log.drop("c3");
        log.append(cell("c4", "slow loop", CellOutcome.TIMED_OUT));
        Map<String, LoggedCell> all = new LinkedHashMap<>();
        for (String id : List.of("c1", "c2", "c3", "c4")) {
            all.put(id, log.find(id).orElseThrow());
        }

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(log.kept()), all, List.of("q1.csv")));

        assertEquals(List.of("good version"), codeCells(notebook).stream().map(NotebookBuilderTest::joined).toList());
    }

    @Test
    void aLayoutNamingACellTheMapDoesNotHoldIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> built(List.of(new NotebookItem.CellRef("c9")), Map.of(), List.of()));
    }

    @Test
    void theHeaderListsTheCohortFilesFromTheRecordsAndNotFromTheCode() throws Exception {
        LoggedCell one = cell("c1", "pd.read_csv('other.csv')", CellOutcome.SUCCEEDED);

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(List.of(one)), byId(one), List.of("11111111-2222.csv")));

        String header = joined(notebook.path("cells").get(0));
        assertTrue(header.contains("11111111-2222.csv"), header);
        assertFalse(header.contains("other.csv"), header);
        assertTrue(header.toLowerCase().contains("outputs are not included"), header);
    }

    @Test
    void aFileNameThatIsNotAPlainScratchNameIsLeftOutOfTheHeader() throws Exception {
        LoggedCell one = cell("c1", "x", CellOutcome.SUCCEEDED);
        List<String> files = List.of("../etc/passwd", "a b.csv", "`; rm -rf ~`.csv", "q1\n# injected.csv", "ok.csv");

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(List.of(one)), byId(one), files));

        String header = joined(notebook.path("cells").get(0));
        assertTrue(header.contains("ok.csv"), header);
        for (String bad : List.of("etc/passwd", "a b.csv", "rm -rf", "injected")) {
            assertFalse(header.contains(bad), header);
        }
    }

    @Test
    void codeSurvivesVerbatimWhateverItContains() throws Exception {
        String tricky = "s = \"\"\"triple\nquoted\"\"\"\r\n%matplotlib inline\n!ls -la\nprint('héllo ✓ \u2028 end')\n";
        LoggedCell one = cell("c1", tricky, CellOutcome.SUCCEEDED);

        JsonNode notebook = notebook(built(NotebookItem.defaultLayout(List.of(one)), byId(one), List.of("q1.csv")));

        assertEquals(tricky, joined(codeCells(notebook).get(0)));
    }

    @Test
    void anEmptyLayoutStillMakesAValidNotebookWithOnlyTheHeader() throws Exception {
        JsonNode notebook = notebook(built(List.of(), Map.of(), List.of()));

        assertEquals(1, notebook.path("cells").size());
        assertEquals("markdown", notebook.path("cells").get(0).path("cell_type").asText());
    }
}
