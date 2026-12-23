package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyScriptBuilderTest {

    private static LoggedCell cell(String id, String code) {
        return new LoggedCell(id, code, CellOutcome.SUCCEEDED, List.of(), false, new OutputHashes("CANARY-strict", "CANARY-fig"), null);
    }

    private static Map<String, LoggedCell> byId(LoggedCell... cells) {
        Map<String, LoggedCell> map = new LinkedHashMap<>();
        for (LoggedCell cell : cells) {
            map.put(cell.cellId(), cell);
        }
        return map;
    }

    private static String script(List<NotebookItem> items, Map<String, LoggedCell> cells, List<String> files) {
        return new String(PyScriptBuilder.build(items, cells, files, false), StandardCharsets.UTF_8);
    }

    @Test
    void theHeaderSaysAVariantsFileIsNotAPlainExport() {
        LoggedCell one = cell("c1", "x = 1");
        List<NotebookItem> layout = NotebookItem.defaultLayout(List.of(one));

        String both = script(layout, byId(one), List.of("cohort-1a.csv", "variants-2b.csv"));
        String cohortOnly = script(layout, byId(one), List.of("cohort-1a.csv"));
        String variantsOnly = script(layout, byId(one), List.of("variants-2b.csv"));

        assertTrue(both.indexOf("cohort-1a.csv") < both.indexOf(DownloadHeader.VARIANTS), both);
        assertTrue(both.indexOf(DownloadHeader.VARIANTS) < both.indexOf("variants-2b.csv"), both);
        assertFalse(cohortOnly.contains(DownloadHeader.VARIANTS), cohortOnly);
        assertFalse(variantsOnly.contains(DownloadHeader.RUN_IT), variantsOnly);
    }

    @Test
    void theHeaderSaysWhetherTheCodeWasReproduced() {
        LoggedCell one = cell("c1", "x = 1");
        List<NotebookItem> layout = NotebookItem.defaultLayout(List.of(one));

        String matched = new String(PyScriptBuilder.build(layout, byId(one), List.of(), true), StandardCharsets.UTF_8);
        String unchecked = new String(PyScriptBuilder.build(layout, byId(one), List.of(), false), StandardCharsets.UTF_8);

        assertTrue(matched.contains("# " + DownloadHeader.REPRODUCED), matched);
        assertFalse(matched.contains(DownloadHeader.NOT_REPRODUCED), matched);
        assertTrue(unchecked.contains("# " + DownloadHeader.NOT_REPRODUCED), unchecked);
    }

    @Test
    void theScriptHoldsTheRightCellsInOrderEachUnderACellMarker() {
        LoggedCell one = cell("c1", "first = 1");
        LoggedCell two = cell("c2", "second = 2");

        String text = script(NotebookItem.defaultLayout(List.of(one, two)), byId(one, two), List.of("q1.csv"));

        int first = text.indexOf("first = 1");
        int second = text.indexOf("second = 2");
        assertTrue(first > 0 && second > first, text);
        assertEquals(2, text.lines().filter(line -> line.equals("# %%")).count(), text);
        assertFalse(text.contains("CANARY"));
    }

    @Test
    void theHeaderIsCommentsThatNameTheFilesFromTheRecords() {
        LoggedCell one = cell("c1", "pd.read_csv('other.csv')");

        String text = script(NotebookItem.defaultLayout(List.of(one)), byId(one), List.of("q1.csv", "../bad"));

        String header = text.substring(0, text.indexOf("# %%"));
        assertTrue(header.lines().allMatch(line -> line.isEmpty() || line.startsWith("#")), header);
        assertTrue(header.contains("q1.csv"), header);
        assertFalse(header.contains("other.csv") || header.contains("bad"), header);
    }

    @Test
    void codeIsVerbatimAndEndsWithANewline() {
        String tricky = "x = \"\"\"a\nb\"\"\"\r\n%magic\n!shell\nprint('héllo')";
        LoggedCell one = cell("c1", tricky);

        String text = script(NotebookItem.defaultLayout(List.of(one)), byId(one), List.of());

        assertTrue(text.contains(tricky + "\n"), text);
    }

    @Test
    void markdownIsCommentedOutLineByLineSoItCanNeverRun() {
        List<NotebookItem> items =
            List.of(new NotebookItem.Markdown("# Title\nplain\r\nclassic mac\rimport os\u2028import sys\u000bimport pty\u0085import re"));

        String text = script(items, Map.of(), List.of());

        String body = text.substring(text.indexOf("# %% [markdown]"));
        // Every line Python (or an IDE) would see after the marker must be a comment.
        for (String line : body.split("\\R", -1)) {
            assertTrue(line.isEmpty() || line.startsWith("#"), "not a comment: [" + line + "]");
        }
        assertTrue(body.contains("import os") && body.contains("import sys"), "the words are kept, as comments");
    }

    @Test
    void aLayoutNamingAnUnknownCellIsRefused() {
        assertThrows(
            IllegalArgumentException.class, () -> PyScriptBuilder.build(List.of(new NotebookItem.CellRef("c9")), Map.of(), List.of(), false)
        );
    }
}
