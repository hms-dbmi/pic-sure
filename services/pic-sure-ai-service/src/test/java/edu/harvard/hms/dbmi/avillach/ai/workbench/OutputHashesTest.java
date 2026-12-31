package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class OutputHashesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SandboxMessage out(String text) {
        return new SandboxMessage.Stream("stdout", text);
    }

    private static SandboxMessage png(String base64) {
        return new SandboxMessage.Result("image/png", new TextNode(base64), null);
    }

    @Test
    void sameMessagesGiveSameHashes() {
        List<SandboxMessage> messages = List.of(out("mean 44.2"), png("AAAA"));

        assertEquals(OutputHashes.of(messages), OutputHashes.of(List.copyOf(messages)));
        assertNotNull(OutputHashes.of(messages).strict());
        assertNotNull(OutputHashes.of(messages).figures());
    }

    @Test
    void changedStdoutChangesStrictOnly() {
        OutputHashes before = OutputHashes.of(List.of(out("mean 44.2"), png("AAAA")));
        OutputHashes after = OutputHashes.of(List.of(out("mean 44.3"), png("AAAA")));

        assertNotEquals(before.strict(), after.strict());
        assertEquals(before.figures(), after.figures());
    }

    @Test
    void changedPngChangesFiguresOnly() {
        OutputHashes before = OutputHashes.of(List.of(out("mean 44.2"), png("AAAA")));
        OutputHashes after = OutputHashes.of(List.of(out("mean 44.2"), png("BBBB")));

        assertEquals(before.strict(), after.strict());
        assertNotEquals(before.figures(), after.figures());
    }

    @Test
    void aTableHashesTheSameWhateverOrderItsKeysCameIn() throws Exception {
        SandboxMessage first = new SandboxMessage.Result(
            "application/vnd.picsure.table+json", JSON.readTree("{\"columns\":[],\"rows\":[[1]],\"totalRows\":1}"), null
        );
        SandboxMessage second = new SandboxMessage.Result(
            "application/vnd.picsure.table+json", JSON.readTree("{\"totalRows\":1,\"rows\":[[1]],\"columns\":[]}"), null
        );

        assertEquals(OutputHashes.of(List.of(first)), OutputHashes.of(List.of(second)));
    }

    @Test
    void aChangedTableChangesStrict() throws Exception {
        SandboxMessage first = new SandboxMessage.Result("application/vnd.picsure.table+json", JSON.readTree("{\"rows\":[[1]]}"), null);
        SandboxMessage second = new SandboxMessage.Result("application/vnd.picsure.table+json", JSON.readTree("{\"rows\":[[2]]}"), null);

        assertNotEquals(OutputHashes.of(List.of(first)).strict(), OutputHashes.of(List.of(second)).strict());
    }

    @Test
    void tracebackDoesNotChangeStrictButTheErrorTypeAndMessageDo() {
        SandboxMessage plain = new SandboxMessage.Error("KeyError", "'bmi'", List.of("line 1"));
        SandboxMessage coloured = new SandboxMessage.Error("KeyError", "'bmi'", List.of("\u001b[0;31mline 1 at /tmp/x.py"));
        SandboxMessage other = new SandboxMessage.Error("ValueError", "'bmi'", List.of("line 1"));

        assertEquals(OutputHashes.of(List.of(plain)).strict(), OutputHashes.of(List.of(coloured)).strict());
        assertNotEquals(OutputHashes.of(List.of(plain)).strict(), OutputHashes.of(List.of(other)).strict());
    }

    @Test
    void shiftingTheBoundaryBetweenMessagesDoesNotCollide() {
        assertNotEquals(OutputHashes.of(List.of(out("ab"), out("c"))).strict(), OutputHashes.of(List.of(out("a"), out("bc"))).strict());
    }

    @Test
    void theStreamNameCounts() {
        assertNotEquals(
            OutputHashes.of(List.of(new SandboxMessage.Stream("stdout", "x"))).strict(),
            OutputHashes.of(List.of(new SandboxMessage.Stream("stderr", "x"))).strict()
        );
    }

    @Test
    void anUnknownTypeIsHashedByItsName() {
        assertNotEquals(
            OutputHashes.of(List.of(new SandboxMessage.Unknown("html"))).strict(),
            OutputHashes.of(List.of(new SandboxMessage.Unknown("svg"))).strict()
        );
    }

    @Test
    void noMessagesStillHash() {
        assertNotNull(OutputHashes.of(List.of()).strict());
        assertNotEquals(OutputHashes.of(List.of()).strict(), OutputHashes.of(List.of(out(""))).strict());
    }
}
