package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Builds the {@code .py} download from the cell log's code text and the loaded-file records alone. Cells are separated by {@code # %%}
 * markers, which editors treat as cells. Markdown is written as comments, one comment per line of any kind, so no text the model wrote can
 * become code.
 */
final class PyScriptBuilder {

    private PyScriptBuilder() {}

    /**
     * @param items the cells and markdown to include, in order
     * @param cellsById the log's cells, by id
     * @param cohortFiles the cohort files the session loaded, from the service's records
     * @param reproduced whether a replay of exactly these cells matched, which the header says
     * @return the script, as UTF-8
     * @throws IllegalArgumentException when an item names a cell that is not in {@code cellsById}
     */
    static byte[] build(List<NotebookItem> items, Map<String, LoggedCell> cellsById, List<String> cohortFiles, boolean reproduced) {
        StringBuilder script = new StringBuilder();
        comment(script, DownloadHeader.TITLE);
        comment(script, DownloadHeader.NO_OUTPUTS);
        comment(script, reproduced ? DownloadHeader.REPRODUCED : DownloadHeader.NOT_REPRODUCED);
        List<String> files = DownloadHeader.usableFiles(cohortFiles);
        if (files.isEmpty()) {
            comment(script, DownloadHeader.NO_FILE);
        } else {
            files(script, DownloadHeader.RUN_IT, files.stream().filter(file -> !DownloadHeader.isVariants(file)).toList());
            files(script, DownloadHeader.VARIANTS, files.stream().filter(DownloadHeader::isVariants).toList());
        }
        for (NotebookItem item : items) {
            script.append('\n');
            if (item instanceof NotebookItem.CellRef ref) {
                LoggedCell cell = cellsById.get(ref.cellId());
                if (cell == null) {
                    throw new IllegalArgumentException("The script names a cell the log does not hold.");
                }
                script.append("# %%\n").append(cell.code());
                if (!cell.code().endsWith("\n")) {
                    script.append('\n');
                }
            } else if (item instanceof NotebookItem.Markdown text) {
                script.append("# %% [markdown]\n");
                comment(script, text.text());
            }
        }
        return script.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Writes the text as comment lines, splitting on every line break Python or an editor might see, so none can start a code line. */
    private static void files(StringBuilder script, String howToGetThem, List<String> files) {
        if (!files.isEmpty()) {
            comment(script, howToGetThem);
            files.forEach(file -> comment(script, "  " + file));
        }
    }

    private static void comment(StringBuilder script, String text) {
        for (String line : text.split("\\R", -1)) {
            script.append(line.isEmpty() ? "#" : "# " + line).append('\n');
        }
    }
}
