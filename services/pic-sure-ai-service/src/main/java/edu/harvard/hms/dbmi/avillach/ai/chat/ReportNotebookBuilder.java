package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import edu.harvard.hms.dbmi.avillach.ai.chat.ReportDraft.Section;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput;

/**
 * Builds the draft report ({@code .ipynb}, nbformat 4.5). Unlike {@link NotebookBuilder}'s file it carries results, so it is given only
 * outputs that {@link edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs} let through. The headings, the note at the top and the
 * description of the data are the service's own; only the text between them is the model's.
 */
final class ReportNotebookBuilder {

    static final String DRAFT_NOTE =
        "**AI-written draft for judging feasibility. Not a finished paper.** Check every number and claim against the tables, charts and "
            + "code before using it.\n\n**This file contains results.** Share it only as the rules for this data allow. It may show small "
            + "groups or individual points on a chart.";
    static final String RESULTS_GONE = "The results of this step are no longer available. Run the cell to make them again.";
    /** Every report's code is run again, so unlike the code download this never means that nobody checked. */
    static final String NOT_CONFIRMED =
        "Not reproduced: the assistant ran this code again in a clean session, and either the check did not finish or at least one result "
            + "came out different. Run it yourself before relying on the results.";
    static final String NOT_SHOWN =
        "**Check these numbers first.** The Results text gives them, but no result in this file shows them. Some may be worked out from "
            + "results that are shown: ";
    static final String REFERENCES_TO_FILL = "_To be filled in by the researcher._";
    static final String CHECK_CITATION = "_Written by the assistant from the attached paper. Check this citation._";
    static final String DATA_CITATION = "**Data citation:** _to be added._";

    private static final ObjectMapper JSON = new ObjectMapper();

    private ReportNotebookBuilder() {}

    /**
     * @param draft a finished report
     * @param cellsById the kept cells, by id
     * @param outputsById what each cell showed, as far as it may leave; a cell that is absent has lost its results
     * @param loads the files the session loaded, from the service's records
     * @return the notebook, as UTF-8 JSON
     * @throws IllegalArgumentException when the report names a cell that is not in {@code cellsById}
     */
    static byte[] build(
        ReportDraft draft, Map<String, LoggedCell> cellsById, Map<String, List<CellOutput.Item>> outputsById, List<LoadedData> loads
    ) {
        ObjectNode notebook = NotebookBuilder.empty();
        ArrayNode cells = (ArrayNode) notebook.path("cells");
        int[] counter = {0};
        List<LoadedData> used = usedBy(draft, cellsById, loads);
        cells.add(NotebookBuilder.markdown(counter, "# " + draft.title()));
        cells.add(NotebookBuilder.markdown(counter, note(draft, used, outputsById)));
        for (Section section : Section.values()) {
            List<ReportDraft.Item> items = draft.sections().getOrDefault(section, List.of());
            cells.add(NotebookBuilder.markdown(counter, "## " + section.heading()));
            if (section == Section.METHODS) {
                cells.add(NotebookBuilder.markdown(counter, data(used)));
            }
            for (ReportDraft.Item item : items) {
                switch (item) {
                    case ReportDraft.Text text -> cells.add(NotebookBuilder.markdown(counter, text.markdown()));
                    case ReportDraft.Cell cell -> {
                        cells.add(code(counter, cellsById.get(cell.cellId()), outputsById.get(cell.cellId())));
                        if (cell.caption() != null) {
                            cells.add(NotebookBuilder.markdown(counter, cell.caption()));
                        }
                    }
                }
            }
            if (section == Section.REFERENCES) {
                String note = items.isEmpty() ? REFERENCES_TO_FILL : CHECK_CITATION;
                cells.add(NotebookBuilder.markdown(counter, note + "\n\n" + DATA_CITATION));
            }
        }
        return NotebookBuilder.write(notebook);
    }

    /** @return the loads the report's code names, or all of them when it names none, such as when it builds the file name */
    private static List<LoadedData> usedBy(ReportDraft draft, Map<String, LoggedCell> cellsById, List<LoadedData> loads) {
        String code =
            draft.cellIds().stream().map(cellsById::get).filter(Objects::nonNull).map(LoggedCell::code).collect(Collectors.joining("\n"));
        List<LoadedData> named = loads.stream().filter(load -> code.contains(load.file())).toList();
        return named.isEmpty() ? loads : named;
    }

    /** @return the line naming numbers no result shows, or nothing when there are none or a cell's results are gone */
    private static String notShown(ReportDraft draft, Map<String, List<CellOutput.Item>> outputsById) {
        if (!outputsById.keySet().containsAll(draft.cellIds())) {
            return "";
        }
        List<String> shown = draft.cellIds().stream().flatMap(id -> outputsById.get(id).stream()).map(ReportNumbers::shownIn).toList();
        List<String> missing = ReportNumbers.notShown(ReportNumbers.resultsText(draft), shown);
        return missing.isEmpty() ? "" : "\n\n" + NOT_SHOWN + String.join(", ", missing) + ".";
    }

    private static String note(ReportDraft draft, List<LoadedData> loads, Map<String, List<CellOutput.Item>> outputsById) {
        String reproduced = draft.reproduced() ? DownloadHeader.REPRODUCED : NOT_CONFIRMED;
        return DRAFT_NOTE + notShown(draft, outputsById) + "\n\n" + reproduced + "\n\n" + NotebookBuilder.howToRun(usableFiles(loads));
    }

    private static List<String> usableFiles(List<LoadedData> loads) {
        return DownloadHeader.usableFiles(loads.stream().map(LoadedData::file).toList());
    }

    private static String data(List<LoadedData> loads) {
        StringBuilder text = new StringBuilder("### Data\n\n");
        List<String> usable = usableFiles(loads);
        List<LoadedData> shown = loads.stream().filter(load -> usable.contains(load.file())).toList();
        if (shown.isEmpty()) {
            return text.append(DownloadHeader.NO_FILE).toString();
        }
        for (LoadedData load : shown) {
            text.append(FilterText.code(load.file())).append("\n\n- Rows: ").append(load.rows() < 0 ? "not recorded" : load.rows())
                .append("\n- Variables: ").append(load.columns().stream().map(FilterText::code).collect(Collectors.joining(", ")))
                .append('\n');
            if (load.filters().isEmpty()) {
                text.append("- No filters\n");
            } else {
                text.append("- Filters:\n");
                load.filters().forEach(filter -> text.append("    - ").append(filter).append('\n'));
            }
            text.append('\n');
        }
        return text.toString().stripTrailing();
    }

    private static ObjectNode code(int[] counter, LoggedCell logged, List<CellOutput.Item> outputs) {
        if (logged == null) {
            throw new IllegalArgumentException("The report names a cell the log does not hold.");
        }
        ObjectNode cell = NotebookBuilder.code(counter, logged.code());
        ((ObjectNode) cell.path("metadata")).putObject("jupyter").put("source_hidden", true);
        ArrayNode shown = (ArrayNode) cell.path("outputs");
        if (outputs == null) {
            display(shown).set("text/plain", NotebookBuilder.source(RESULTS_GONE));
            return cell;
        }
        for (CellOutput.Item item : outputs) {
            switch (item) {
                case CellOutput.TextItem text -> text(shown, text);
                case CellOutput.FigureItem figure -> display(shown).put("image/png", figure.png())
                    .put("text/plain", figure.alt() == null ? "Chart" : figure.alt());
                case CellOutput.TableItem table -> {
                    ObjectNode data = display(shown);
                    data.set("text/html", NotebookBuilder.source(html(table)));
                    data.set("text/plain", NotebookBuilder.source(plain(table)));
                }
                case CellOutput.WithheldItem withheld -> display(shown).set("text/plain", NotebookBuilder.source(withheld.reason()));
                case CellOutput.ErrorItem error -> throw new IllegalArgumentException("A report never holds an error.");
            }
        }
        return cell;
    }

    private static void text(ArrayNode outputs, CellOutput.TextItem text) {
        if (text.stream() == null) {
            display(outputs).set("text/plain", NotebookBuilder.source(text.text()));
        } else {
            outputs.addObject().put("output_type", "stream").put("name", text.stream()).set("text", NotebookBuilder.source(text.text()));
        }
    }

    /** @return the data of a new output, for its types to be put in */
    private static ObjectNode display(ArrayNode outputs) {
        ObjectNode output = outputs.addObject().put("output_type", "display_data");
        output.putObject("metadata");
        return output.putObject("data");
    }

    private static String html(CellOutput.TableItem table) {
        StringBuilder html = new StringBuilder("<table>\n<thead><tr>");
        table.columns().forEach(column -> html.append("<th>").append(escaped(column.name())).append("</th>"));
        html.append("</tr></thead>\n<tbody>\n");
        for (List<JsonNode> row : table.rows()) {
            html.append("<tr>");
            row.forEach(value -> html.append("<td>").append(escaped(shown(value))).append("</td>"));
            html.append("</tr>\n");
        }
        return html.append("</tbody>\n</table>").toString();
    }

    private static String plain(CellOutput.TableItem table) {
        String head = table.columns().stream().map(CellOutput.TableColumn::name).collect(Collectors.joining("\t"));
        return head
            + table.rows().stream().map(row -> "\n" + row.stream().map(ReportNotebookBuilder::shown).collect(Collectors.joining("\t")))
                .collect(Collectors.joining());
    }

    private static String shown(JsonNode value) {
        return value == null || value.isNull() ? "" : value.asText();
    }

    private static String escaped(String text) {
        return String.valueOf(text).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
            .replace("'", "&#39;");
    }
}
