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
    void whereTheKernelCutsPrintedTextDoesNotCount() {
        SandboxMessage warning = new SandboxMessage.Stream("stderr", "careful");

        assertEquals(
            OutputHashes.of(List.of(out("ab"), warning, out("c"))).strict(), OutputHashes.of(List.of(out("a"), out("bc"), warning)).strict()
        );
        assertNotEquals(OutputHashes.of(List.of(out("abc"))).strict(), OutputHashes.of(List.of(out("abd"))).strict());
    }

    @Test
    void aWarningFromAnotherKernelProcessIsTheSameWarning() {
        String warning = "/tmp/ipykernel_%d/2252392923.py:%d: SettingWithCopyWarning: \nA value is trying to be set on a copy";
        String first = OutputHashes.of(List.of(new SandboxMessage.Stream("stderr", warning.formatted(7, 11)))).strict();

        assertEquals(first, OutputHashes.of(List.of(new SandboxMessage.Stream("stderr", warning.formatted(34, 11)))).strict());
        assertNotEquals(first, OutputHashes.of(List.of(new SandboxMessage.Stream("stderr", warning.formatted(34, 12)))).strict());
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

    @Test
    void theClockInAModelSummaryDoesNotCount() {
        String summary =
            "Date:                %s   Pseudo R-squ.:                 0.01426\nTime:                        %s   Log-Likelihood:                %s";
        String first = OutputHashes.of(List.of(out(summary.formatted("Wed, 30 Dec 2026", "19:27:34", "-3337.1")))).strict();

        assertEquals(first, OutputHashes.of(List.of(out(summary.formatted("Thu, 31 Dec 2026", "00:01:02", "-3337.1")))).strict());
        assertNotEquals(first, OutputHashes.of(List.of(out(summary.formatted("Wed, 30 Dec 2026", "19:27:34", "-3337.2")))).strict());
    }

    @Test
    void theClockInASummaryShownAsAResultDoesNotCount() {
        String html = "<th>Date:</th> <td>Wed, 30 Dec 2026</td> <th>Time:</th> <td>%s</td> <td>%s</td>";
        String first = OutputHashes
            .of(List.of(new SandboxMessage.Result("text/html", TextNode.valueOf(html.formatted("19:27:34", "1")), null))).strict();

        assertEquals(
            first,
            OutputHashes.of(List.of(new SandboxMessage.Result("text/html", TextNode.valueOf(html.formatted("19:27:35", "1")), null)))
                .strict()
        );
        assertNotEquals(
            first,
            OutputHashes.of(List.of(new SandboxMessage.Result("text/html", TextNode.valueOf(html.formatted("19:27:35", "2")), null)))
                .strict()
        );
    }

}
