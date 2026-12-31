package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Done;
import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Output;
import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Ready;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BridgeProtocolTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final BridgeProtocol protocol = new BridgeProtocol(1_000);

    @Test
    void parsesReadyWithKernelList() throws Exception {
        Ready ready = assertInstanceOf(Ready.class, protocol.parse("{\"type\":\"ready\",\"kernels\":[\"a\",\"b\"]}"));
        assertEquals(Set.of("a", "b"), ready.kernels());
        assertNull(ready.kernel());
    }

    @Test
    void parsesReadyForOneKernel() throws Exception {
        Ready ready = assertInstanceOf(Ready.class, protocol.parse("{\"type\":\"ready\",\"kernel\":\"a\"}"));
        assertEquals("a", ready.kernel());
        assertEquals(Set.of(), ready.kernels());
    }

    @Test
    void parsesStreamIntoSandboxMessageStream() throws Exception {
        Output out =
            assertInstanceOf(Output.class, protocol.parse("{\"type\":\"stream\",\"cell\":\"c1\",\"stream\":\"stderr\",\"text\":\"hi\"}"));
        assertEquals("c1", out.cell());
        assertEquals(new SandboxMessage.Stream("stderr", "hi"), out.message());
    }

    @Test
    void anIntegerCellIdIsKeptAsText() throws Exception {
        Output out =
            assertInstanceOf(Output.class, protocol.parse("{\"type\":\"stream\",\"cell\":7,\"stream\":\"stdout\",\"text\":\"x\"}"));
        assertEquals("7", out.cell());
    }

    @Test
    void parsesAllowedResultMimes() throws Exception {
        JsonNode table = JSON.readTree("{\"columns\":[\"a\"],\"rows\":[[1]]}");
        SandboxMessage.Result t =
            result("{\"type\":\"result\",\"cell\":\"c\",\"mime\":\"" + ModelViewGate.TABLE_MIME + "\",\"body\":" + table + "}");
        assertEquals(table, t.body());
        SandboxMessage.Result png =
            result("{\"type\":\"result\",\"cell\":\"c\",\"mime\":\"image/png\",\"body\":\"AAAA\"," + "\"description\":{\"title\":\"T\"}}");
        assertEquals("AAAA", png.body().asText());
        assertEquals("T", png.description().get("title").asText());
        SandboxMessage.Result text = result("{\"type\":\"result\",\"cell\":\"c\",\"mime\":\"text/plain\",\"body\":\"2\"}");
        assertEquals("text/plain", text.mime());
        assertNull(text.description());
    }

    @Test
    void aDisallowedMimeBecomesUnknownSoTheGateWithholdsIt() throws Exception {
        for (String mime : List.of("text/html", "image/svg+xml", "application/javascript")) {
            Output out = assertInstanceOf(
                Output.class, protocol.parse("{\"type\":\"result\",\"cell\":\"c\",\"mime\":\"" + mime + "\",\"body\":\"x\"}")
            );
            assertEquals(new SandboxMessage.Unknown("result:" + mime), out.message());
        }
    }

    @Test
    void parsesErrorWithMissingTracebackAsEmptyList() throws Exception {
        Output out = assertInstanceOf(
            Output.class, protocol.parse("{\"type\":\"error\",\"cell\":\"c\",\"ename\":\"ValueError\",\"evalue\":\"bad\"}")
        );
        SandboxMessage.Error error = assertInstanceOf(SandboxMessage.Error.class, out.message());
        assertEquals("ValueError", error.ename());
        assertEquals(List.of(), error.traceback());
    }

    @Test
    void parsesDone() throws Exception {
        assertEquals(new Done("c", "ok"), protocol.parse("{\"type\":\"done\",\"cell\":\"c\",\"status\":\"ok\"}"));
        assertEquals(new Done("c", "error"), protocol.parse("{\"type\":\"done\",\"cell\":\"c\",\"status\":\"error\"}"));
    }

    @Test
    void everythingElseIsAProtocolViolation() {
        List<String> bad = List.of(
            "not json", "[]", "\"x\"", "{}", "{\"type\":\"ready\"}{\"type\":\"ready\",\"kernels\":[]}", "{\"type\":\"nope\"}",
            "{\"type\":42}", "{\"type\":\"stream\",\"stream\":\"stdout\",\"text\":\"x\"}",
            "{\"type\":\"stream\",\"cell\":\"c\",\"stream\":\"stdin\",\"text\":\"x\"}",
            "{\"type\":\"stream\",\"cell\":\"c\",\"stream\":\"stdout\"}",
            "{\"type\":\"stream\",\"cell\":{\"a\":1},\"stream\":\"stdout\",\"text\":\"x\"}",
            "{\"type\":\"done\",\"cell\":\"c\",\"status\":\"weird\"}", "{\"type\":\"ready\",\"kernels\":\"a\"}",
            "{\"type\":\"result\",\"cell\":\"c\",\"body\":\"x\"}"
        );
        for (String line : bad) {
            assertThrows(ProtocolViolation.class, () -> protocol.parse(line), line);
        }
    }

    @Test
    void aLineOverTheCapIsAViolationEvenIfItIsValidJson() {
        String padded = "{\"type\":\"stream\",\"cell\":\"c\",\"stream\":\"stdout\",\"text\":\"" + "x".repeat(1_000) + "\"}";
        assertThrows(ProtocolViolation.class, () -> protocol.parse(padded));
    }

    @Test
    void theViolationMessageNeverCarriesTheLine() {
        ProtocolViolation violation = assertThrows(ProtocolViolation.class, () -> protocol.parse("CANARY-123 not json"));
        assertFalse(violation.getMessage().contains("CANARY"));
    }

    @Test
    void outgoingExecEscapesCodeAsOneJsonLine() throws Exception {
        String code = "print(\"hi\")\n{\"type\":\"shutdown\"}\n";
        String line = BridgeProtocol.exec("conv-1", "c1", code);
        assertFalse(line.contains("\n"));
        JsonNode parsed = JSON.readTree(line);
        assertEquals("exec", parsed.get("type").asText());
        assertEquals("conv-1", parsed.get("kernel").asText());
        assertEquals("c1", parsed.get("cell").asText());
        assertEquals(code, parsed.get("code").asText());
    }

    @Test
    void outgoingControlMessages() throws Exception {
        assertEquals("interrupt", JSON.readTree(BridgeProtocol.interrupt("k", "c")).get("type").asText());
        assertEquals("restart", JSON.readTree(BridgeProtocol.restart("k")).get("type").asText());
        assertEquals("k", JSON.readTree(BridgeProtocol.shutdown("k")).get("kernel").asText());
        assertFalse(JSON.readTree(BridgeProtocol.shutdown(null)).has("kernel"));
    }

    private SandboxMessage.Result result(String line) throws Exception {
        Output out = assertInstanceOf(Output.class, protocol.parse(line));
        return assertInstanceOf(SandboxMessage.Result.class, out.message());
    }
}
