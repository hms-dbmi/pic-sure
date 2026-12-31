package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate.Limits;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage.Error;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage.Result;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage.Stream;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage.Unknown;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelViewGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATIENT_ID = "patient_num";
    private static final String CANARY = "CANARY-7f3a";
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3};

    private static final List<String> PATIENT_ID_VARIANTS = List.of(
        "patient_num", "Patient_Num", " PATIENT_NUM ", "\uFEFFpatient_num", "\"patient_num\"", "patient\u200B_num", "\uFF50atient_num",
        "\u201Cpatient_num\u201D", "\u201Epatient_num\u201C", "patient\u0000_num", "pat\u0301ient_num", "PAT\u0130ENT_NUM",
        "\u2119atient_num", "\u2032patient_num\u2032", "patient_num\u02BC", "patient_num / ", "patient num", "patient-num", "Patient.Num"
    );

    private final ModelViewGate gate = new ModelViewGate(Limits.defaults());

    private JsonNode view(CellOutcome outcome, SandboxMessage... messages) {
        return gate.view(List.of(messages), outcome, PATIENT_ID).content();
    }

    private static JsonNode view(Limits limits, SandboxMessage... messages) {
        return new ModelViewGate(limits).view(List.of(messages), CellOutcome.SUCCEEDED, PATIENT_ID).content();
    }

    private JsonNode view(SandboxMessage... messages) {
        return view(CellOutcome.SUCCEEDED, messages);
    }

    /** A table body as the sandbox sends it: columns with dtypes, rows, totalRows and truncated. */
    private static ObjectNode tableBody(List<String> columns, int rows, long totalRows, boolean truncated) {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode cols = body.putArray("columns");
        columns.forEach(name -> cols.addObject().put("name", name).put("dtype", "int64"));
        ArrayNode data = body.putArray("rows");
        for (int i = 0; i < rows; i++) {
            ArrayNode row = data.addArray();
            for (int c = 0; c < columns.size(); c++) {
                row.add(i * 10 + c);
            }
        }
        body.put("totalRows", totalRows);
        body.put("truncated", truncated);
        return body;
    }

    private static ArrayNode row(ObjectNode body, int index) {
        return (ArrayNode) body.get("rows").get(index);
    }

    private static Result table(ObjectNode body) {
        return new Result(ModelViewGate.TABLE_MIME, body, null);
    }

    private static List<Integer> firstColumn(JsonNode rows) {
        List<Integer> out = new ArrayList<>();
        rows.forEach(row -> out.add(row.get(0).asInt()));
        return out;
    }

    // ---- tables ----

    @Test
    void tableWithinTheRowLimitKeepsShapeDtypesNamesAndCells() {
        JsonNode table = view(table(tableBody(List.of("age", "sex"), 3, 3, false))).path("results").get(0);

        assertEquals("table", table.path("kind").asText());
        assertEquals(List.of(3, 2), List.of(table.path("shape").get(0).asInt(), table.path("shape").get(1).asInt()));
        assertEquals("age", table.path("columns").get(0).path("name").asText());
        assertEquals("int64", table.path("columns").get(0).path("dtype").asText());
        assertEquals(3, table.path("rows").size());
        assertEquals(10, table.path("rows").get(1).get(0).asInt());
        assertTrue(table.path("first_rows").isMissingNode());
    }

    @Test
    void tableOverTheRowLimitKeepsEdgesAndTheDroppedCount() {
        Limits limits = new Limits(10, 2, 100, 100, 8_000, 4_000, 10, 2_000_000, true);
        JsonNode table = view(limits, table(tableBody(List.of("age"), 12, 12, false))).path("results").get(0);

        assertTrue(table.path("rows").isMissingNode());
        assertEquals(List.of(0, 10), firstColumn(table.path("first_rows")));
        assertEquals(List.of(100, 110), firstColumn(table.path("last_rows")));
        assertEquals(8, table.path("dropped_rows").asInt());
        assertEquals(12, table.path("shape").get(0).asInt());
        assertEquals("age", table.path("columns").get(0).path("name").asText());
    }

    @Test
    void tableTheSandboxCutShortKeepsOnlyItsFirstRows() {
        // 5 rows came, but the table has 50,000: its last rows were never sent, so none are claimed.
        Limits limits = new Limits(4, 2, 100, 100, 8_000, 4_000, 10, 2_000_000, true);
        JsonNode table = view(limits, table(tableBody(List.of("age"), 5, 50_000, true))).path("results").get(0);

        assertEquals(2, table.path("first_rows").size());
        assertTrue(table.path("last_rows").isMissingNode());
        assertEquals(49_998, table.path("dropped_rows").asInt());
        assertEquals(50_000, table.path("shape").get(0).asInt());
    }

    @Test
    void tableWithThePatientIdColumnIsWithheldWholeWithAMessage() {
        for (String name : PATIENT_ID_VARIANTS) {
            ObjectNode body = tableBody(List.of("age", name), 2, 2, false);
            row(body, 0).set(0, JSON.getNodeFactory().textNode(CANARY));
            JsonNode view = view(table(body));
            JsonNode entry = view.path("results").get(0);

            assertEquals("table", entry.path("kind").asText(), name);
            assertEquals(ModelViewGate.PATIENT_TABLE_WITHHELD, entry.path("withheld").asText(), name);
            assertFalse(view.toString().contains(CANARY), name);
            assertTrue(entry.path("rows").isMissingNode() && entry.path("columns").isMissingNode(), name);
        }
    }

    @Test
    void tableCellsColumnNamesAndLabelsAreLengthLimited() {
        String longText = "x".repeat(500);
        ObjectNode body = tableBody(List.of(longText), 1, 1, false);
        row(body, 0).set(0, JSON.getNodeFactory().textNode(longText));
        JsonNode table = view(table(body)).path("results").get(0);

        assertEquals(101, table.path("columns").get(0).path("name").asText().length());
        assertEquals(101, table.path("rows").get(0).get(0).asText().length());
    }

    @Test
    void malformedTablesAreWithheldNotGuessedAt() {
        ObjectNode nested = tableBody(List.of("a"), 1, 1, false);
        row(nested, 0).removeAll().addObject().put("k", CANARY);
        ObjectNode ragged = tableBody(List.of("a", "b"), 1, 1, false);
        row(ragged, 0).remove(1);
        ObjectNode noColumns = tableBody(List.of(), 0, 0, false);
        ObjectNode tooWide = tableBody(IntStream.range(0, 101).mapToObj(i -> "c" + i).toList(), 1, 1, false);
        ObjectNode notAnObject = JSON.createObjectNode();
        ObjectNode nullName = tableBody(List.of("a"), 1, 1, false);
        ((ObjectNode) nullName.get("columns").get(0)).putNull("name");
        ObjectNode numericName = tableBody(List.of("a"), 1, 1, false);
        ((ObjectNode) numericName.get("columns").get(0)).put("name", 7);

        for (ObjectNode body : List.of(nested, ragged, noColumns, tooWide, notAnObject, nullName, numericName)) {
            JsonNode view = view(table(body));
            assertTrue(view.path("results").get(0).has("withheld"), body.toString());
            assertFalse(view.toString().contains(CANARY));
        }
        assertTrue(view(new Result(ModelViewGate.TABLE_MIME, null, null)).path("results").get(0).has("withheld"));
    }

    // ---- printed rows ----

    @Test
    void printedRowsWithThePatientIdColumnAreWithheld() {
        for (
            String text : List.of(
                "\n--- First 5 rows ---\n   patient_num  AGE\n0    771234   45\n1    771235   46\n", "patient_num,AGE\n771234,45\n",
                "             AGE\npatient_num     \n771234        45\n", "|    |   patient_num |\n|  0 |  771234 |\n",
                "[{'patient_num': 771234, 'AGE': 45}]", "{'patient_num': {0: 771234}}"
            )
        ) {
            for (
                SandboxMessage message : List.of(
                    new Stream("stdout", text), new Stream("stderr", text),
                    new Result(ModelViewGate.TEXT_MIME, JSON.getNodeFactory().textNode(text), null)
                )
            ) {
                String view = view(message).toString();
                assertFalse(view.contains("771234"), text);
                assertTrue(view.contains(ModelViewGate.PATIENT_TEXT_WITHHELD), text);
            }
        }
    }

    @Test
    void printedSummariesThatNameThePatientIdColumnAreKept() {
        for (
            String text : List.of(
                "Index(['patient_num', 'AGE'], dtype='object')", "patient_num      int64\nAGE    float64\n",
                "patient_num: 500 unique\nAGE: 70\n",
                " #   Column       Non-Null Count  Dtype\n 0   patient_num  500 non-null    int64\n 1   AGE          480 non-null    int64\n",
                "       patient_num   AGE\ncount  500.0  480.0\n25%  12.0  40.0\n", "AGE\n45    12\n46    9\n"
            )
        ) {
            assertEquals(text, view(new Stream("stdout", text)).path("stdout").path("excerpt").asText());
        }
    }

    // ---- errors ----

    @Test
    void errorReachesTheModelAsTypeMessageAndLine() {
        JsonNode view = view(
            CellOutcome.ERRORED,
            new Error(
                "KeyError", "'age_group'",
                List.of(
                    "\u001B[0;31m---\u001B[0m", "Cell \u001B[1;32mIn[3], line 7\u001B[0m", "    df['age_group']", "KeyError: 'age_group'"
                )
            )
        );

        assertEquals("error", view.path("status").asText());
        assertEquals("KeyError", view.path("error").path("type").asText());
        assertEquals("'age_group'", view.path("error").path("message").asText());
        assertEquals(7, view.path("error").path("line").asInt());
    }

    @Test
    void errorMessageIsPassedThroughUnfilteredButLengthLimited() {
        // Errors are not filtered (the model needs them), so a value in the message is shown; it is cut at the limit.
        String message = "bad value " + CANARY + " " + "y".repeat(10_000);
        JsonNode error = view(CellOutcome.ERRORED, new Error("ValueError", message, List.of())).path("error");

        assertTrue(error.path("message").asText().contains(CANARY));
        assertEquals(4_000, error.path("message").asText().length());
        assertEquals(message.length() - 4_000, error.path("message_dropped_chars").asInt());
        assertTrue(error.path("line").isMissingNode());
    }

    @Test
    void onlyTheFirstErrorIsShownAndTheRestAreCounted() {
        JsonNode view = view(
            CellOutcome.ERRORED, new Error("A", "first", List.of()), new Error("B", "second", List.of()), new Error("C", "third", List.of())
        );

        assertEquals("A", view.path("error").path("type").asText());
        assertEquals(2, view.path("errors_omitted").asInt());
    }

    @Test
    void errorTracebackIsNotSent() {
        JsonNode view = view(CellOutcome.ERRORED, new Error("E", "m", List.of("File x, line 1", "secret " + CANARY)));

        assertFalse(view.toString().contains(CANARY));
    }

    // ---- figures ----

    private static Result figure(byte[] png, String title) {
        ObjectNode description = JSON.createObjectNode();
        if (title != null) {
            description.put("title", title);
        }
        ObjectNode axis = description.putArray("axes").addObject();
        axis.put("title", "By sex").put("xlabel", "Age").putNull("ylabel");
        return new Result(ModelViewGate.PNG_MIME, JSON.getNodeFactory().textNode(Base64.getEncoder().encodeToString(png)), description);
    }

    private static final Limits IMAGES_ON = new Limits(25, 5, 100, 100, 8_000, 4_000, 10, 2_000_000, true);

    @Test
    void figureIsItsTitleAndAxisLabelsAndNeverTheImage() {
        for (Limits limits : List.of(IMAGES_ON, Limits.defaults())) {
            JsonNode figure = view(limits, figure(PNG, "Mean age")).path("results").get(0);

            assertEquals("figure", figure.path("kind").asText());
            assertEquals("Mean age", figure.path("title").asText());
            assertEquals("By sex", figure.path("axes").get(0).path("title").asText());
            assertEquals("Age", figure.path("axes").get(0).path("xlabel").asText());
            assertTrue(figure.path("axes").get(0).path("ylabel").isMissingNode());
            assertTrue(figure.path("image").isMissingNode());
            assertFalse(figure.toString().contains(Base64.getEncoder().encodeToString(PNG)));
        }
    }

    @Test
    void theImageNoteNamesTheToolThatReadsChartsOnlyWhenImagesAreOn() {
        assertEquals(
            "call view_chart to ask what it shows", view(IMAGES_ON, figure(PNG, "T")).path("results").get(0).path("image_note").asText()
        );
        assertEquals(
            "not sent: the model does not take images", view(figure(PNG, "T")).path("results").get(0).path("image_note").asText(),
            "off by default"
        );
    }

    @Test
    void figureThatIsNotAPngOrIsTooLargeKeepsItsLabelsAndLosesTheImage() {
        byte[] notPng = "<svg>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] big = new byte[2_000_001];
        System.arraycopy(PNG, 0, big, 0, PNG.length);
        Result badBase64 = new Result(ModelViewGate.PNG_MIME, JSON.getNodeFactory().textNode("!!not base64!!"), null);

        for (Result bad : List.of(figure(notPng, "T"), figure(big, "T"), badBase64)) {
            JsonNode figure = view(IMAGES_ON, bad).path("results").get(0);
            assertTrue(figure.path("image_note").asText().startsWith("withheld"), bad.toString().substring(0, 40));
        }
        assertEquals("T", view(figure(notPng, "T")).path("results").get(0).path("title").asText());
    }

    // ---- stdout and text ----

    @Test
    void stdoutIsALineCountAndAnExcerpt() {
        JsonNode stdout = view(new Stream("stdout", "mean 54\nn 10"), new Stream("stdout", "\nlast\n")).path("stdout");

        assertEquals(3, stdout.path("lines").asInt());
        assertEquals("mean 54\nn 10\nlast\n", stdout.path("excerpt").asText());
        assertTrue(stdout.path("dropped_chars").isMissingNode());
    }

    @Test
    void outputBeyondTheLimitIsTruncatedAndTheModelIsToldHowMuchWasDropped() {
        String text = ("line " + CANARY + "\n").repeat(2_000);
        JsonNode stdout = view(new Stream("stdout", text)).path("stdout");

        assertEquals(8_000, stdout.path("excerpt").asText().length());
        assertEquals(text.length() - 8_000, stdout.path("dropped_chars").asInt());
        assertEquals(2_000, stdout.path("lines").asInt());
    }

    @Test
    void noBytesOfRawStdoutBeyondTheExcerptReachTheView() {
        String head = "a".repeat(8_000);
        String text = head + CANARY + "\n";
        JsonNode view = view(new Stream("stdout", text), new Stream("stderr", head + CANARY));

        assertFalse(view.toString().contains(CANARY));
        assertEquals(head, view.path("stdout").path("excerpt").asText());
        assertEquals(head, view.path("stderr").path("excerpt").asText());
    }

    @Test
    void anExcerptNeverEndsInHalfASurrogatePair() {
        String text = "a".repeat(7_999) + "\uD83D\uDE00 tail";
        Limits limits = new Limits(25, 5, 100, 100, 8_000, 4_000, 10, 2_000_000, true);
        JsonNode stdout = view(limits, new Stream("stdout", text)).path("stdout");

        assertEquals("a".repeat(7_999), stdout.path("excerpt").asText());
        assertEquals(text.length() - 7_999, stdout.path("dropped_chars").asInt());
    }

    @Test
    void nullTracebackLinesAreSkippedWhereverTheyAre() {
        List<String> middle = new ArrayList<>();
        middle.add(null);
        middle.add("Cell In[1], line 3");
        middle.add(null);
        middle.add("Cell In[2], line 9");
        List<String> trailing = new ArrayList<>();
        trailing.add("Cell In[1], line 3");
        trailing.add(null);
        List<String> onlyNulls = new ArrayList<>();
        onlyNulls.add(null);
        onlyNulls.add(null);

        assertEquals(9, view(CellOutcome.ERRORED, new Error("E", "m", middle)).path("error").path("line").asInt());
        assertEquals(3, view(CellOutcome.ERRORED, new Error("E", "m", trailing)).path("error").path("line").asInt());
        assertTrue(view(CellOutcome.ERRORED, new Error("E", "m", onlyNulls)).path("error").path("line").isMissingNode());
    }

    @Test
    void aTextResultIsTreatedLikeStdoutSoADataFrameReprCannotCarryRows() {
        String repr = "   age  sex\n0   31    F\n" + " ".repeat(8_000) + CANARY;
        JsonNode result = view(new Result(ModelViewGate.TEXT_MIME, JSON.getNodeFactory().textNode(repr), null)).path("results").get(0);

        assertEquals("text", result.path("kind").asText());
        assertFalse(result.toString().contains(CANARY));
        assertTrue(result.path("dropped_chars").asInt() > 0);
    }

    // ---- fail closed ----

    @Test
    void unknownResultTypesAreWithheldWithAMessage() {
        for (String mime : List.of("text/html", "image/svg+xml", "application/json", "")) {
            JsonNode view = view(new Result(mime, JSON.getNodeFactory().textNode("<b>" + CANARY + "</b>"), null));

            assertTrue(view.path("results").get(0).path("withheld").asText().contains("withheld"), mime);
            assertFalse(view.toString().contains(CANARY), mime);
        }
    }

    @Test
    void unknownMessageTypesAndStreamsAreWithheldAndCounted() {
        JsonNode view = view(new Unknown("display_html"), new Stream("stdin", CANARY), new Stream(null, CANARY));

        assertEquals(3, view.path("withheld_messages").asInt());
        assertTrue(view.has("withheld_note"));
        assertFalse(view.toString().contains(CANARY));
    }

    @Test
    void everyMessageTypeIsHandled() {
        // A sealed interface makes the switch in the gate exhaustive, so a new message type does not compile until it is handled; this runs
        // every current one through at once.
        JsonNode view = view(
            new Stream("stdout", "x"), new Result(ModelViewGate.TEXT_MIME, JSON.getNodeFactory().textNode("y"), null),
            new Error("E", "m", List.of()), new Unknown("u")
        );

        assertTrue(view.has("stdout") && view.has("results") && view.has("error") && view.has("withheld_messages"));
    }

    @Test
    void resultsBeyondTheCapAreCounted() {
        Limits limits = new Limits(25, 5, 100, 100, 8_000, 4_000, 2, 2_000_000, true);
        List<SandboxMessage> messages = IntStream.range(0, 5)
            .mapToObj(i -> (SandboxMessage) new Result(ModelViewGate.TEXT_MIME, JSON.getNodeFactory().textNode("r" + i), null)).toList();
        JsonNode view = new ModelViewGate(limits).view(messages, CellOutcome.SUCCEEDED, PATIENT_ID).content();

        assertEquals(2, view.path("results").size());
        assertEquals(3, view.path("results_omitted").asInt());
    }

    @Test
    void canaryInTablesTitlesAndColumnNamesOnlyAppearsWhereTheRulesAllow() {
        // Cells and column names of a table with no patient-id column are shown by design; the same canary in a patient-id table is not.
        ObjectNode body = tableBody(List.of(CANARY + "_col", PATIENT_ID), 1, 1, false);
        assertFalse(view(table(body)).toString().contains(CANARY));
        assertTrue(view(table(tableBody(List.of(CANARY + "_col"), 1, 1, false))).toString().contains(CANARY));
    }

    // ---- status and input checks ----

    @Test
    void statusFollowsTheOutcome() {
        assertEquals("ok", view(CellOutcome.SUCCEEDED).path("status").asText());
        assertEquals("error", view(CellOutcome.ERRORED).path("status").asText());
        assertEquals("timeout", view(CellOutcome.TIMED_OUT).path("status").asText());
    }

    @Test
    void aPatientIdNameFromAFileHeaderIsNormalizedToo() {
        for (String header : PATIENT_ID_VARIANTS) {
            ObjectNode body = tableBody(List.of("age", "patient_num"), 2, 2, false);
            JsonNode entry = gate.view(List.of(table(body)), CellOutcome.SUCCEEDED, header).content().path("results").get(0);

            assertEquals(ModelViewGate.PATIENT_TABLE_WITHHELD, entry.path("withheld").asText(), header);
        }
    }

    @Test
    void columnsThatOnlyResembleThePatientIdAreNotWithheld() {
        for (String name : List.of("patient_number", "___", "\u200B", "patient")) {
            ObjectNode body = tableBody(List.of("age", name), 2, 2, false);
            JsonNode entry = view(table(body)).path("results").get(0);

            assertTrue(entry.path("withheld").isMissingNode(), name);
        }
    }

    @Test
    void aWideTableThatHasThePatientIdColumnIsToldItIsPatientLevel() {
        List<String> names = new ArrayList<>(IntStream.range(0, 150).mapToObj(i -> "c" + i).toList());
        for (int position : List.of(names.size(), 0)) {
            List<String> withId = new ArrayList<>(names);
            withId.add(position, "patient_num");
            JsonNode entry = view(table(tableBody(withId, 1, 1, false))).path("results").get(0);

            assertEquals(ModelViewGate.PATIENT_TABLE_WITHHELD, entry.path("withheld").asText(), "position " + position);
        }
    }

    @Test
    void aPatientIdNameThatIsOnlyNoiseIsRefused() {
        for (String header : List.of("\"\"", "\uFEFF", "\u201C\u201D", "\u200B ")) {
            assertThrows(IllegalArgumentException.class, () -> gate.view(List.of(), CellOutcome.SUCCEEDED, header), header);
        }
    }

    @Test
    void aTableWithExactlyTheMaxColumnsIsStillShown() {
        ObjectNode body = tableBody(IntStream.range(0, 100).mapToObj(i -> "c" + i).toList(), 1, 1, false);
        JsonNode entry = view(table(body)).path("results").get(0);

        assertEquals(100, entry.path("columns").size());
        assertTrue(entry.path("withheld").isMissingNode());
    }

    @Test
    void aMissingPatientIdColumnNameIsRefusedSoPatientTablesCannotPassUnnoticed() {
        assertThrows(IllegalArgumentException.class, () -> gate.view(List.of(), CellOutcome.SUCCEEDED, null));
        assertThrows(IllegalArgumentException.class, () -> gate.view(List.of(), CellOutcome.SUCCEEDED, "  "));
    }

    @Test
    void limitsMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new Limits(0, 5, 100, 100, 8_000, 4_000, 10, 1, true));
    }

    @Test
    void edgeRowsMustFitTwiceWithinTheRowLimit() {
        assertThrows(
            IllegalArgumentException.class, () -> new Limits(Integer.MAX_VALUE, Integer.MAX_VALUE, 100, 100, 8_000, 4_000, 10, 1, true)
        );
        assertThrows(IllegalArgumentException.class, () -> new Limits(10, 6, 100, 100, 8_000, 4_000, 10, 1, true));
        assertDoesNotThrow(() -> new Limits(10, 5, 100, 100, 8_000, 4_000, 10, 1, true));
    }

    @Test
    void theViewHoldsTheGatedContentOnlyWithNoEnvelope() {
        assertFalse(view(new Stream("stdout", "x")).has("untrusted_sandbox_output"));
    }
}
