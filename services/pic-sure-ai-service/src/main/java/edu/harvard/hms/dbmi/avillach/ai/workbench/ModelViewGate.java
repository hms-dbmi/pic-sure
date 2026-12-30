package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Builds the {@link ModelView} of one run from the sandbox's typed messages: schema, aggregates, charts and errors for the model, with
 * patient-level data withheld on a best-effort basis (see {@code gate-model-view}). It is minimization, not a security boundary: values the
 * model's own code transforms or disguises as aggregates pass.
 *
 * <p>The rules, each of which fails closed (the thing is withheld and the model is told so): <ul> <li>A table keeps its shape, dtypes and
 * column names, and its cells when within the row limit. Over it, only the first and last rows and the dropped count. A table with the
 * patient-id column, or one that is not the expected shape, is withheld whole.</li> <li>An error passes through unfiltered but
 * length-limited, as type, message and line.</li> <li>A figure is the title and axis labels the figure object reported, never its image.
 * {@code image_note} says how to ask what it shows, or why that is not possible.</li> <li>Output text (stdout, stderr and text results) is
 * a line count and a truncated excerpt. No other byte of it is kept. Text that shows rows under the patient-id column's name is withheld
 * whole; ids printed without that name are not recognised.</li> <li>Anything else, a message type or a result type, is withheld.</li> </ul>
 *
 * <p>The result holds the gated content only. The {@code untrusted_sandbox_output} envelope is applied by the tool layer.
 */
public final class ModelViewGate {

    public static final String TABLE_MIME = "application/vnd.picsure.table+json";
    public static final String PNG_MIME = "image/png";
    public static final String TEXT_MIME = "text/plain";

    private static final String MALFORMED_TABLE_WITHHELD = "A table that was not in the expected shape was withheld.";
    static final String PATIENT_TABLE_WITHHELD = "This table was withheld: it has the patient-id column, so it is patient-level data. "
        + "Do not ask for individual patients' rows; compute aggregates (counts, means, distributions) instead.";

    static final String PATIENT_TEXT_WITHHELD =
        "This output was withheld: it shows rows with the patient-id column, so it is patient-level "
            + "data. Do not print individual patients' rows; print aggregates (counts, means, distributions) instead.";

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern CELL_LINE = Pattern.compile("Cell In\\[\\d+\\], line (\\d+)");
    private static final Pattern STRIPPED_FOR_COMPARISON = Pattern.compile("[^\\p{L}\\p{N}]|\\p{Lm}");
    /** A printed row: it starts with a whole number, the row's index or a patient id. {@code 25%}, as describe() prints, is not one. */
    private static final Pattern PRINTED_ROW = Pattern.compile("[\\s|]*\\d+(?:[\\s|,;].*)?");
    private static final Pattern QUOTED_NAME_AND_VALUE = Pattern.compile("['\"]([^'\"\\n]{1,200})['\"]\\s*:\\s*[\\[{]?\\s*['\"]?\\d");
    private static final Pattern ANY_LINE = Pattern.compile("line (\\d+)");

    /**
     * @param tableRowLimit the most rows of a table shown whole; a table over it is cut to its first and last rows
     * @param tableEdgeRows how many first rows, and how many last rows, a cut table keeps. At most half of {@code tableRowLimit}, so a
     *        table over the limit never shows more than the limit
     * @param maxColumns the most columns a table may have; a wider one is withheld
     * @param maxCellChars the longest cell, column name or label kept; longer is cut
     * @param maxOutputChars the longest excerpt kept of output text
     * @param maxErrorChars the longest error message kept
     * @param maxResults the most results of one run shown; the rest are counted
     * @param maxImageBytes the largest PNG the model may ask about; a larger one is withheld
     * @param includeImages whether the model may ask what a figure shows, in a request of its own. Off for a model that takes text only
     */
    public record Limits(
        int tableRowLimit, int tableEdgeRows, int maxColumns, int maxCellChars, int maxOutputChars, int maxErrorChars, int maxResults,
        int maxImageBytes, boolean includeImages
    ) {

        public Limits {
            require(tableRowLimit, "tableRowLimit");
            require(tableEdgeRows, "tableEdgeRows");
            require(maxColumns, "maxColumns");
            require(maxCellChars, "maxCellChars");
            require(maxOutputChars, "maxOutputChars");
            require(maxErrorChars, "maxErrorChars");
            require(maxResults, "maxResults");
            require(maxImageBytes, "maxImageBytes");
            if (2L * tableEdgeRows > tableRowLimit) {
                throw new IllegalArgumentException(
                    "tableEdgeRows (" + tableEdgeRows + ") twice must not exceed tableRowLimit (" + tableRowLimit
                        + "), or a table over the limit would show more than the limit"
                );
            }
        }

        /** @return the defaults, to be tuned once real runs show what the model needs */
        public static Limits defaults() {
            return new Limits(25, 5, 100, 100, 8_000, 4_000, 10, 2_000_000, false);
        }

        private static void require(int value, String name) {
            if (value < 1) {
                throw new IllegalArgumentException(name + " must be at least 1, was " + value);
            }
        }
    }

    private final Limits limits;

    public ModelViewGate(Limits limits) {
        this.limits = Objects.requireNonNull(limits);
    }

    Limits limits() {
        return limits;
    }

    /** @return whether a table's column is the patient-id column, by the same loose match this gate uses */
    static boolean isPatientId(String column, String patientIdColumn) {
        return normalize(patientIdColumn).equals(normalize(column));
    }

    /** @return whether the text shows rows under the patient-id column's name */
    static boolean showsPatientRowsOf(String text, String patientIdColumn) {
        return showsPatientRows(text, normalize(patientIdColumn));
    }

    /**
     * @param messages the typed messages the sandbox sent for the cell, in order
     * @param outcome how the cell ended
     * @param patientIdColumn the patient-id column's name, read from the cohort file's header. Required, so a caller that cannot say what
     *        it is fails and not silently lets patient tables through
     * @return what the model may see of the run
     * @throws IllegalArgumentException if {@code patientIdColumn} is null or has no letter or digit once normalized
     */
    public ModelView view(List<SandboxMessage> messages, CellOutcome outcome, String patientIdColumn) {
        Objects.requireNonNull(outcome);
        String patientId = patientIdColumn == null ? "" : normalize(patientIdColumn);
        if (patientId.isEmpty()) {
            throw new IllegalArgumentException("The patient-id column name is required to gate a run");
        }
        Predicate<String> isPatientId = name -> patientId.equals(normalize(name));

        TextExcerpt stdout = new TextExcerpt(limits.maxOutputChars());
        TextExcerpt stderr = new TextExcerpt(limits.maxOutputChars());
        ArrayNode results = JSON.arrayNode();
        ObjectNode firstError = null;
        int resultsSeen = 0;
        int errorsSeen = 0;
        int withheldMessages = 0;

        for (SandboxMessage message : messages) {
            switch (message) {
                case SandboxMessage.Stream stream -> {
                    if ("stdout".equals(stream.stream())) {
                        stdout.add(stream.text());
                    } else if ("stderr".equals(stream.stream())) {
                        stderr.add(stream.text());
                    } else {
                        withheldMessages++;
                    }
                }
                case SandboxMessage.Result result -> {
                    resultsSeen++;
                    if (results.size() < limits.maxResults()) {
                        results.add(result(result, patientId, isPatientId));
                    }
                }
                case SandboxMessage.Error error -> {
                    errorsSeen++;
                    if (firstError == null) {
                        firstError = error(error);
                    }
                }
                case SandboxMessage.Unknown unknown -> withheldMessages++;
            }
        }

        ObjectNode view = JSON.objectNode();
        view.put("status", switch (outcome) {
            case SUCCEEDED -> "ok";
            case ERRORED -> "error";
            case TIMED_OUT -> "timeout";
        });
        if (stdout.any()) {
            view.set("stdout", text(stdout, patientId));
        }
        if (stderr.any()) {
            view.set("stderr", text(stderr, patientId));
        }
        if (!results.isEmpty()) {
            view.set("results", results);
        }
        if (resultsSeen > results.size()) {
            view.put("results_omitted", resultsSeen - results.size());
        }
        if (firstError != null) {
            view.set("error", firstError);
        }
        if (errorsSeen > 1) {
            view.put("errors_omitted", errorsSeen - 1);
        }
        if (withheldMessages > 0) {
            view.put("withheld_messages", withheldMessages);
            view.put("withheld_note", "Some output from the sandbox was not of a kind that is shown, and was withheld.");
        }
        return new ModelView(view);
    }

    private ObjectNode result(SandboxMessage.Result result, String patientId, Predicate<String> isPatientId) {
        String mime = result.mime();
        if (TABLE_MIME.equals(mime)) {
            return table(result.body(), isPatientId);
        }
        if (PNG_MIME.equals(mime)) {
            return figure(result.body(), result.description());
        }
        if (TEXT_MIME.equals(mime) && result.body() != null && result.body().isTextual()) {
            TextExcerpt text = new TextExcerpt(limits.maxOutputChars());
            text.add(result.body().textValue());
            ObjectNode out = text(text, patientId);
            out.put("kind", "text");
            return out;
        }
        return withheld("result", "A result of a type that is not shown was withheld.");
    }

    // ---- text ----

    private static ObjectNode text(TextExcerpt text, String patientId) {
        ObjectNode out = text.toJson();
        if (showsPatientRows(out.path("excerpt").textValue(), patientId)) {
            out.remove(List.of("excerpt", "dropped_chars"));
            out.put("withheld", PATIENT_TEXT_WITHHELD);
        }
        return out;
    }

    /**
     * Whether the text has the patient-id column's name in a line with a printed row right under it, as a printed data frame does, or as a
     * quoted name with a number after it, as a printed dictionary does.
     */
    private static boolean showsPatientRows(String excerpt, String patientId) {
        Matcher quoted = QUOTED_NAME_AND_VALUE.matcher(excerpt);
        while (quoted.find()) {
            if (patientId.equals(normalize(quoted.group(1)))) {
                return true;
            }
        }
        String above = "";
        for (String line : excerpt.split("\\R")) {
            boolean row = PRINTED_ROW.matcher(line).matches();
            // A line that is itself a row is not a heading: df.info() lists the column's name in numbered lines.
            if (row && normalize(above).contains(patientId)) {
                return true;
            }
            above = row ? "" : line;
        }
        return false;
    }

    // ---- tables ----

    private ObjectNode table(JsonNode body, Predicate<String> isPatientId) {
        if (body == null || !body.isObject() || !body.path("columns").isArray() || !body.path("rows").isArray()) {
            return withheld("table", MALFORMED_TABLE_WITHHELD);
        }
        JsonNode columns = body.get("columns");
        ArrayNode columnsOut = JSON.arrayNode();
        for (JsonNode column : columns) {
            if (!column.isObject() || !column.path("name").isTextual() || !column.path("dtype").isTextual()) {
                return withheld("table", MALFORMED_TABLE_WITHHELD);
            }
            String name = column.get("name").textValue();
            if (isPatientId.test(name)) {
                return withheld("table", PATIENT_TABLE_WITHHELD);
            }
            columnsOut.addObject().put("name", cut(name)).put("dtype", cut(column.get("dtype").textValue()));
        }
        if (columnsOut.isEmpty()) {
            return withheld("table", "A table with no columns was withheld.");
        }
        // After the patient-id check above, so a wide table that has the id column is told why, not just that it is wide.
        if (columnsOut.size() > limits.maxColumns()) {
            return withheld("table", "A table with more columns than are shown was withheld.");
        }

        ArrayNode rows = (ArrayNode) body.get("rows");
        for (JsonNode row : rows) {
            if (!row.isArray() || row.size() != columnsOut.size()) {
                return withheld("table", MALFORMED_TABLE_WITHHELD);
            }
            for (JsonNode cell : row) {
                if (!cell.isValueNode() || cell.isBinary() || cell.isPojo()) {
                    return withheld("table", "A table with nested values was withheld.");
                }
            }
        }

        long reported = body.path("totalRows").canConvertToLong() ? body.path("totalRows").asLong() : rows.size();
        long total = Math.max(reported, rows.size());
        boolean complete = total == rows.size() && !body.path("truncated").asBoolean(false);

        ObjectNode out = JSON.objectNode();
        out.put("kind", "table");
        out.putArray("shape").add(total).add(columnsOut.size());
        out.set("columns", columnsOut);
        int edge = limits.tableEdgeRows();
        if (rows.size() <= limits.tableRowLimit() && complete) {
            out.set("rows", cells(rows, 0, rows.size()));
        } else {
            int first = Math.min(edge, rows.size());
            out.set("first_rows", cells(rows, 0, first));
            int last = 0;
            if (complete) {
                last = Math.min(edge, rows.size() - first);
                out.set("last_rows", cells(rows, rows.size() - last, rows.size()));
            }
            out.put("dropped_rows", total - first - last);
        }
        return out;
    }

    private ArrayNode cells(ArrayNode rows, int from, int to) {
        ArrayNode out = JSON.arrayNode();
        for (int i = from; i < to; i++) {
            ArrayNode row = out.addArray();
            for (JsonNode cell : rows.get(i)) {
                row.add(cell.isTextual() ? JSON.textNode(cut(cell.textValue())) : cell);
            }
        }
        return out;
    }

    // ---- figures ----

    private ObjectNode figure(JsonNode body, JsonNode description) {
        ObjectNode out = JSON.objectNode();
        out.put("kind", "figure");
        if (description != null && description.isObject()) {
            putLabel(out, "title", description.get("title"));
            if (description.path("axes").isArray()) {
                ArrayNode axes = out.putArray("axes");
                for (JsonNode axis : description.get("axes")) {
                    if (axes.size() >= limits.maxColumns()) {
                        break;
                    }
                    ObjectNode axisOut = axes.addObject();
                    putLabel(axisOut, "title", axis.get("title"));
                    putLabel(axisOut, "xlabel", axis.get("xlabel"));
                    putLabel(axisOut, "ylabel", axis.get("ylabel"));
                }
            }
        }
        if (!limits.includeImages()) {
            out.put("image_note", "not sent: the model does not take images");
            return out;
        }
        boolean usable = ChartImages.decode(body, limits.maxImageBytes()) != null;
        out.put("image_note", usable ? "call view_chart to ask what it shows" : "withheld: not a valid PNG within the size limit");
        return out;
    }

    private void putLabel(ObjectNode into, String field, JsonNode label) {
        if (label != null && label.isTextual() && !label.textValue().isBlank()) {
            into.put(field, cut(label.textValue()));
        }
    }

    // ---- errors ----

    private ObjectNode error(SandboxMessage.Error error) {
        ObjectNode out = JSON.objectNode();
        out.put("type", clip(error.ename(), limits.maxCellChars(), out, "type_dropped_chars"));
        out.put("message", clip(error.evalue(), limits.maxErrorChars(), out, "message_dropped_chars"));
        Integer line = lineOf(error.traceback());
        if (line != null) {
            out.put("line", line);
        }
        return out;
    }

    private static Integer lineOf(List<String> traceback) {
        String text = ANSI.matcher(String.join("\n", traceback)).replaceAll("");
        Matcher cell = CELL_LINE.matcher(text);
        Integer line = null;
        while (cell.find()) {
            line = parseLine(cell.group(1));
        }
        if (line != null) {
            return line;
        }
        Matcher any = ANY_LINE.matcher(text);
        while (any.find()) {
            line = parseLine(any.group(1));
        }
        return line;
    }

    private static Integer parseLine(String digits) {
        try {
            return Integer.valueOf(digits);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- helpers ----

    private static ObjectNode withheld(String kind, String message) {
        ObjectNode out = JSON.objectNode();
        out.put("kind", kind);
        out.put("withheld", message);
        return out;
    }

    private static String normalize(String name) {
        // Comparison only, never shown.
        // A header from a file or a pandas column can carry a BOM, quotes, spaces, slashes or lookalike forms.
        // Reducing both sides to lower-cased letters and digits keeps those from hiding a match.
        // Not covered: names built from the id (patient_num_x, "patient_num / visit") and lookalikes NFKC keeps (Cyrillic, U+3164).
        String folded = Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return STRIPPED_FOR_COMPARISON.matcher(folded).replaceAll("");
    }

    private String cut(String value) {
        if (value == null || value.length() <= limits.maxCellChars()) {
            return value;
        }
        return safeCut(value, limits.maxCellChars()) + "…";
    }

    /** Cuts to at most {@code max} chars and records how many were dropped under {@code droppedField}, only when some were. */
    private static String clip(String value, int max, ObjectNode into, String droppedField) {
        String text = value == null ? "" : value;
        if (text.length() <= max) {
            return text;
        }
        String kept = safeCut(text, max);
        into.put(droppedField, text.length() - kept.length());
        return kept;
    }

    private static String safeCut(String value, int max) {
        int end = Math.min(value.length(), max);
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Counts lines and characters of the text it is given and keeps only the first chars that fit the excerpt, so nothing past the limit is
     * held.
     */
    private static final class TextExcerpt {
        private final int maxChars;
        private final StringBuilder kept = new StringBuilder();
        private long chars;
        private long newlines;
        private char last = '\n';

        TextExcerpt(int maxChars) {
            this.maxChars = maxChars;
        }

        void add(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            chars += text.length();
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    newlines++;
                }
            }
            last = text.charAt(text.length() - 1);
            int room = maxChars - kept.length();
            if (room > 0) {
                kept.append(text, 0, Math.min(room, text.length()));
            }
        }

        boolean any() {
            return chars > 0;
        }

        ObjectNode toJson() {
            ObjectNode out = JSON.objectNode();
            out.put("lines", newlines + (last == '\n' ? 0 : 1));
            String excerpt = safeCut(kept.toString(), maxChars);
            out.put("excerpt", excerpt);
            if (chars > excerpt.length()) {
                out.put("dropped_chars", chars - excerpt.length());
            }
            return out;
        }
    }
}
