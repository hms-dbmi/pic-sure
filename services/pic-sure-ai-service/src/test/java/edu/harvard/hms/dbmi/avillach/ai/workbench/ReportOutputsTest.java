package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import static org.assertj.core.api.Assertions.assertThat;

class ReportOutputsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATIENT_ID = "Patient ID";
    private static final String CANARY = "CANARY-7f3a";

    private final ViewRenderer renderer = new ViewRenderer(ViewRenderer.Limits.defaults());
    private final ModelViewGate gate = new ModelViewGate(ModelViewGate.Limits.defaults());
    private final ReportOutputs outputs = new ReportOutputs(renderer, gate);

    private static SandboxMessage table(String column, int rows, long totalRows) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("columns").addObject().put("name", column).put("dtype", "object");
        ArrayNode data = body.putArray("rows");
        for (int i = 0; i < rows; i++) {
            data.addArray().add(CANARY);
        }
        body.put("totalRows", totalRows);
        return new SandboxMessage.Result(ModelViewGate.TABLE_MIME, body, null);
    }

    private static SandboxMessage chart() {
        byte[] png = ByteBuffer.allocate(24).put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}).putInt(13)
            .put(new byte[] {'I', 'H', 'D', 'R'}).putInt(100).putInt(50).array();
        return new SandboxMessage.Result(ModelViewGate.PNG_MIME, TextNode.valueOf(Base64.getEncoder().encodeToString(png)), null);
    }

    private static SandboxMessage result(String text) {
        return new SandboxMessage.Result(ModelViewGate.TEXT_MIME, TextNode.valueOf(text), null);
    }

    private List<CellOutput.Item> of(SandboxMessage... messages) {
        return outputs.of(new UiView(List.of(messages), PATIENT_ID));
    }

    private static void assertLeftOut(List<CellOutput.Item> items, String reason) {
        assertThat(items).singleElement()
            .isInstanceOfSatisfying(CellOutput.WithheldItem.class, item -> assertThat(item.reason()).isEqualTo(reason));
        assertThat(items.toString()).doesNotContain(CANARY);
    }

    @Test
    void aSmallTableAndAChartAreKept() {
        UiView view = new UiView(List.of(table("count", 25, 25), chart(), new SandboxMessage.Stream("stdout", "mean 4\n")), PATIENT_ID);

        assertThat(outputs.of(view)).hasSize(3).isEqualTo(renderer.render(view).items());
    }

    @Test
    void aTableOver25RowsIsLeftOut() {
        assertLeftOut(of(table("sex", 26, 26)), "Table left out: it has more than 25 rows.");
        assertLeftOut(of(table("sex", 10, 500)), "Table left out: it has more than 25 rows.");
    }

    @Test
    void aTableWithThePatientIdColumnIsLeftOut() {
        assertLeftOut(of(table("patient_id", 2, 2)), "Table left out: it has the patient ID column.");
        assertLeftOut(of(table("patient_id", 200, 200)), "Table left out: it has the patient ID column.");
    }

    @Test
    void printedPatientRowsAreLeftOut() {
        String rows = "   Patient ID  sex\n0  1234  " + CANARY + "\n";
        assertLeftOut(of(new SandboxMessage.Stream("stdout", rows)), ReportOutputs.PATIENT_TEXT);
        assertLeftOut(of(result(rows)), ReportOutputs.PATIENT_TEXT);
    }

    @Test
    void textOver8000CharactersIsLeftOut() {
        assertThat(of(result("x".repeat(8_000)))).singleElement().isInstanceOf(CellOutput.TextItem.class);
        assertLeftOut(of(result(CANARY + "x".repeat(8_000))), ReportOutputs.LONG_TEXT);
    }

    @Test
    void stderrIsDroppedWithNoNote() {
        assertThat(of(new SandboxMessage.Stream("stderr", CANARY))).isEmpty();
    }

    @Test
    void anErrorCarriesNoneOfItsText() {
        assertLeftOut(of(new SandboxMessage.Error("KeyError", CANARY, List.of(CANARY))), ReportOutputs.ERROR);
    }

    @Test
    void withNoPatientIdColumnKnownTablesAndTextAreLeftOut() {
        List<CellOutput.Item> items = outputs.of(new UiView(List.of(table("count", 1, 1), result(CANARY), chart())));

        assertThat(items).hasSize(3);
        assertThat(items.get(0)).isInstanceOf(CellOutput.WithheldItem.class);
        assertThat(items.get(1)).isInstanceOf(CellOutput.WithheldItem.class);
        assertThat(items.get(2)).isInstanceOf(CellOutput.FigureItem.class);
        assertThat(items.toString()).doesNotContain(CANARY);
    }

    @Test
    void theModelSeesWhatItSawWhenTheCodeRan() {
        List<SandboxMessage> messages = List.of(table("sex", 200, 200), chart(), new SandboxMessage.Stream("stdout", "hi\n"));

        assertThat(outputs.modelView(new UiView(messages, PATIENT_ID)).orElseThrow())
            .isEqualTo(gate.view(messages, CellOutcome.SUCCEEDED, PATIENT_ID));
        assertThat(outputs.modelView(new UiView(messages))).isEmpty();
    }
}
