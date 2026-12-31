package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Builds the {@code .ipynb} download (nbformat 4.5) from the cell log's code text and the loaded-file records alone. It is never given a
 * view, an output or an error, so none can reach the file: every code cell has empty {@code outputs} and a null {@code execution_count}.
 */
final class NotebookBuilder {

    private static final ObjectMapper JSON = new ObjectMapper();

    private NotebookBuilder() {}

    /**
     * @param items the cells and markdown to include, in order
     * @param cellsById the log's cells, by id
     * @param cohortFiles the cohort files the session loaded, from the service's records
     * @param reproduced whether a replay of exactly these cells matched, which the header says
     * @return the notebook, as UTF-8 JSON
     * @throws IllegalArgumentException when an item names a cell that is not in {@code cellsById}
     */
    static byte[] build(List<NotebookItem> items, Map<String, LoggedCell> cellsById, List<String> cohortFiles, boolean reproduced) {
        ObjectNode notebook = empty();
        ArrayNode cells = (ArrayNode) notebook.path("cells");
        int[] counter = {0};
        cells.add(markdown(counter, headerMarkdown(DownloadHeader.usableFiles(cohortFiles), reproduced)));
        for (NotebookItem item : items) {
            if (item instanceof NotebookItem.CellRef ref) {
                LoggedCell cell = cellsById.get(ref.cellId());
                if (cell == null) {
                    throw new IllegalArgumentException("The notebook names a cell the log does not hold.");
                }
                cells.add(code(counter, cell.code()));
            } else if (item instanceof NotebookItem.Markdown text) {
                cells.add(markdown(counter, text.text()));
            }
        }
        return write(notebook);
    }

    /** @return a notebook with an empty list of cells */
    static ObjectNode empty() {
        ObjectNode notebook = JSON.createObjectNode();
        notebook.put("nbformat", 4);
        notebook.put("nbformat_minor", 5);
        ObjectNode metadata = notebook.putObject("metadata");
        metadata.putObject("kernelspec").put("display_name", "Python 3").put("language", "python").put("name", "python3");
        metadata.putObject("language_info").put("name", "python");
        notebook.putArray("cells");
        return notebook;
    }

    static byte[] write(ObjectNode notebook) {
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(notebook).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A notebook of strings could not be written", e);
        }
    }

    private static String headerMarkdown(List<String> files, boolean reproduced) {
        return "# " + DownloadHeader.TITLE + "\n\n" + DownloadHeader.NO_OUTPUTS + "\n\n"
            + (reproduced ? DownloadHeader.REPRODUCED : DownloadHeader.NOT_REPRODUCED) + "\n\n" + howToRun(files);
    }

    /** @return which files the code reads and how to get them, for usable file names only */
    static String howToRun(List<String> files) {
        if (files.isEmpty()) {
            return DownloadHeader.NO_FILE;
        }
        StringBuilder text = new StringBuilder();
        files(text, DownloadHeader.RUN_IT, files.stream().filter(file -> !DownloadHeader.isVariants(file)).toList());
        files(text, DownloadHeader.VARIANTS, files.stream().filter(DownloadHeader::isVariants).toList());
        return text.toString().stripTrailing();
    }

    private static void files(StringBuilder text, String howToGetThem, List<String> files) {
        if (!files.isEmpty()) {
            text.append(howToGetThem).append("\n\n");
            files.forEach(file -> text.append("- `").append(file).append("`\n"));
            text.append('\n');
        }
    }

    static ObjectNode markdown(int[] counter, String text) {
        ObjectNode cell = JSON.createObjectNode();
        cell.put("cell_type", "markdown");
        cell.put("id", "cell-" + ++counter[0]);
        cell.putObject("metadata");
        cell.set("source", source(text));
        return cell;
    }

    static ObjectNode code(int[] counter, String code) {
        ObjectNode cell = JSON.createObjectNode();
        cell.put("cell_type", "code");
        cell.put("id", "cell-" + ++counter[0]);
        cell.putObject("metadata");
        cell.putNull("execution_count");
        cell.putArray("outputs");
        cell.set("source", source(code));
        return cell;
    }

    /** The text as a list of lines, each keeping its line ending, so joining them gives the text back exactly. */
    static ArrayNode source(String text) {
        ArrayNode lines = JSON.createArrayNode();
        List<String> pieces = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                pieces.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            pieces.add(text.substring(start));
        }
        pieces.forEach(lines::add);
        return lines;
    }
}
