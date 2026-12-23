package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reading a paper: the PDF goes to the fixed script in the owner's sandbox, and what comes back is checked like anything it says. */
class SandboxRunnerPaperTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = SandboxSessionTest.IMAGE;
    private static final byte[] PDF = "%PDF-1.4 pretend".getBytes(StandardCharsets.UTF_8);
    private static final PaperLimits LIMITS = new PaperLimits(10_485_760, 50, 100_000, 500, Duration.ofSeconds(30));

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    SandboxRunner runner;

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(IMAGE);
        bridge = new FakeBridge(runtime);
        bridge.onReceive = line -> {
            try {
                var message = JSON.readTree(line);
                if (message.get("type").asText().equals("exec")) {
                    bridge.last().emit("{\"type\":\"done\",\"cell\":\"" + message.get("cell").asText() + "\",\"status\":\"ok\"}");
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };
        RunnerConfig config = RunnerConfig.defaults(IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30));
        runner = new SandboxRunner(
            new ScratchStorage(runtime, IMAGE, "10001:10001"), runtime, bridge, config, new ModelViewGate(ModelViewGate.Limits.defaults()),
            new InMemoryViewSink(50)
        );
        scriptPrints("{\"ok\": true, \"pages\": [\"one\", \"two\"]}\n");
    }

    private void scriptPrints(String stdout) {
        runtime.onExec = (args, stdin) -> new RuntimeCommands.Result(0, stdout);
    }

    private void load(String owner) {
        runner.loadData(owner, "q1.csv", new ByteArrayInputStream("patient_id,age\n1,40\n".getBytes(StandardCharsets.UTF_8)));
    }

    private void assertTheCohortIsStillLoaded(String owner) {
        assertEquals(CellOutcome.SUCCEEDED, runner.run(owner, "conv", "ok", Duration.ofMillis(150), 2).outcome());
    }

    @Test
    void readsAPaperWithNoSessionYetAndALaterLoadUsesTheSameSandbox() {
        AtomicReference<byte[]> piped = new AtomicReference<>();
        runtime.onExec = (args, stdin) -> {
            piped.set(stdin);
            return new RuntimeCommands.Result(0, "{\"ok\": true, \"pages\": [\"one\", \"two\"]}\n");
        };

        PaperText paper = runner.readPaper("alice", PDF, LIMITS);
        load("alice");
        assertTheCohortIsStillLoaded("alice");

        assertEquals(List.of("one", "two"), paper.pages());
        assertArrayEquals(PDF, piped.get());
        assertEquals(1, bridge.started.size(), "one sandbox for the paper and the cohort");
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void theExecArgumentsAreFixed() {
        runner.readPaper("alice", PDF, LIMITS);

        List<String> exec = runtime.commands.stream().filter(c -> c.getFirst().equals("exec")).findFirst().orElseThrow();
        assertEquals(
            List.of(
                "exec", "-i", bridge.last().name, "/opt/venv/bin/python", "-I", "/opt/sandbox/parse_pdf.py", "50", "100000", "500", "30"
            ), exec
        );
    }

    @Test
    void eachErrorCodeBecomesItsReason() {
        Map<String, PaperException.Reason> codes = Map.of(
            "not_pdf", PaperException.Reason.NOT_PDF, "damaged", PaperException.Reason.DAMAGED, "locked", PaperException.Reason.LOCKED,
            "no_text", PaperException.Reason.NO_TEXT, "too_many_pages", PaperException.Reason.TOO_MANY_PAGES, "too_much_text",
            PaperException.Reason.TOO_MUCH_TEXT, "timeout", PaperException.Reason.TIMEOUT
        );
        assertEquals(PaperException.Reason.values().length, codes.size());

        codes.forEach((code, reason) -> {
            scriptPrints("{\"ok\": false, \"error\": \"" + code + "\"}\n");
            PaperException e = assertThrows(PaperException.class, () -> runner.readPaper("alice", PDF, LIMITS), code);
            assertEquals(reason, e.reason());
        });
    }

    @Test
    void aFailedParseKeepsTheLoadedCohort() {
        load("alice");

        scriptPrints("{\"ok\": false, \"error\": \"damaged\"}\n");
        assertThrows(PaperException.class, () -> runner.readPaper("alice", PDF, LIMITS));
        assertTheCohortIsStillLoaded("alice");

        runtime.onExec = (args, stdin) -> new RuntimeCommands.Result(137, "");
        assertThrows(WorkbenchException.class, () -> runner.readPaper("alice", PDF, LIMITS));
        assertTheCohortIsStillLoaded("alice");

        runtime.onExec = (args, stdin) -> {
            throw new IOException("timed out");
        };
        assertThrows(WorkbenchException.class, () -> runner.readPaper("alice", PDF, LIMITS));
        assertTheCohortIsStillLoaded("alice");
        assertEquals(1, bridge.started.size());
    }

    @Test
    void outputThatBreaksTheContractIsRefused() {
        load("alice");
        PaperLimits small = new PaperLimits(1_000, 2, 5, 1, Duration.ofSeconds(30));
        List<String> broken = List.of(
            "", "SECRET not json", "[]", "{\"ok\": \"true\", \"pages\": [\"a\"]}", "{\"ok\": true}", "{\"ok\": true, \"pages\": []}",
            "{\"ok\": true, \"pages\": [\"a\", \"b\", \"c\"]}", "{\"ok\": true, \"pages\": [\"abc\", \"def\"]}",
            "{\"ok\": true, \"pages\": [\"a\", 7]}", "{\"ok\": false, \"error\": \"SECRET\"}", "{\"ok\": false}",
            "{\"ok\": true, \"pages\": [\"a\"]} {\"ok\": true}"
        );

        for (String output : broken) {
            scriptPrints(output);
            WorkbenchException e = assertThrows(WorkbenchException.class, () -> runner.readPaper("alice", PDF, small), output);
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains("SECRET"), "the sandbox's words are not repeated");
            }
        }
        assertTheCohortIsStillLoaded("alice");
        assertEquals(1, bridge.started.size());
    }

    @Test
    void charactersAreCountedAsTheScriptCountsThem() {
        // Python counts a character outside the basic plane once, Java's length twice.
        scriptPrints("{\"ok\": true, \"pages\": [\"\\ud835\\udefd\\ud835\\udefd\\ud835\\udefd\"]}");

        PaperText paper = runner.readPaper("alice", PDF, new PaperLimits(1_000, 1, 3, 1, Duration.ofSeconds(30)));

        assertEquals(6, paper.pages().getFirst().length());
    }

    @Test
    void aSessionWhoseSandboxDiedIsReplaced() throws Exception {
        runner.readPaper("alice", PDF, LIMITS);
        bridge.last().eof();
        for (int i = 0; i < 100 && !runtime.volumes().isEmpty(); i++) {
            Thread.sleep(20);
        }

        PaperText paper = runner.readPaper("alice", PDF, LIMITS);

        assertEquals(2, paper.pages().size());
        assertEquals(2, bridge.started.size());
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void closingTheSessionDuringAParseIsNotAReadPaper() {
        runtime.onExec = (args, stdin) -> {
            runner.close("alice");
            return new RuntimeCommands.Result(0, "{\"ok\": true, \"pages\": [\"one\"]}\n");
        };

        assertThrows(WorkbenchException.class, () -> runner.readPaper("alice", PDF, LIMITS));

        assertTrue(runtime.volumes().isEmpty());
        assertTrue(runtime.containers.isEmpty());
    }

    @Test
    void aReplayWithAPaperButNoCohortIsRefusedAndDoesNotBlockTheOwner() throws Exception {
        runner.readPaper("alice", PDF, LIMITS);

        assertThrows(
            WorkbenchException.class, () -> runner.replay("alice", "conv", List.of(new ReplayCell("c1", "ok")), Duration.ofMillis(150), 2)
        );

        // From another thread, since the owner's lock is reentrant.
        CompletableFuture.runAsync(() -> load("alice")).get(5, TimeUnit.SECONDS);
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3};

    private static String page(byte[] png) {
        return "{\"ok\": true, \"png\": \"" + java.util.Base64.getEncoder().encodeToString(png) + "\"}\n";
    }

    @Test
    void aPageIsDrawnByTheFixedScriptInTheOwnersSandbox() {
        AtomicReference<byte[]> piped = new AtomicReference<>();
        runtime.onExec = (args, stdin) -> {
            piped.set(stdin);
            return new RuntimeCommands.Result(0, page(PNG));
        };

        assertArrayEquals(PNG, runner.renderPaperPage("alice", PDF, 3, LIMITS));

        assertArrayEquals(PDF, piped.get());
        List<String> exec = runtime.commands.stream().filter(c -> c.getFirst().equals("exec")).findFirst().orElseThrow();
        assertEquals(
            List.of(
                "exec", "-i", bridge.last().name, "/opt/venv/bin/python", "-I", "/opt/sandbox/render_page.py", "3", "1568", "30", "2000000"
            ), exec
        );
    }

    @Test
    void aPageThatIsNotAPngWithinTheLimitIsRefusedAndTheSessionIsKept() {
        load("alice");
        byte[] big = java.util.Arrays.copyOf(PNG, 2_000_001);
        List<String> broken = List.of(
            "", "SECRET not json", "[]", "{\"ok\": true}", "{\"ok\": \"true\", \"png\": \"\"}",
            page("<svg>SECRET".getBytes(StandardCharsets.UTF_8)), page(big), page(PNG) + page(PNG), "{\"ok\": false, \"error\": \"SECRET\"}"
        );

        for (String output : broken) {
            scriptPrints(output);
            WorkbenchException e = assertThrows(WorkbenchException.class, () -> runner.renderPaperPage("alice", PDF, 1, LIMITS));
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains("SECRET"), "the sandbox's words are not repeated");
            }
        }
        assertTheCohortIsStillLoaded("alice");
        assertEquals(1, bridge.started.size());
    }

    @Test
    void aPageThatIsSlowOrCannotBeDrawnIsAFailureThatKeepsTheSession() {
        load("alice");

        scriptPrints("{\"ok\": false, \"error\": \"timeout\"}\n");
        WorkbenchException slow = assertThrows(WorkbenchException.class, () -> runner.renderPaperPage("alice", PDF, 1, LIMITS));
        assertTrue(slow.getMessage().contains("too long"), slow.getMessage());

        runtime.onExec = (args, stdin) -> new RuntimeCommands.Result(2, ""); // an older sandbox image has no such script
        assertThrows(WorkbenchException.class, () -> runner.renderPaperPage("alice", PDF, 1, LIMITS));
        assertTheCohortIsStillLoaded("alice");
    }

    @Test
    void aPapersTextIsNotInItsStringForm() {
        assertFalse(new PaperText(List.of("CANARY")).toString().contains("CANARY"));
    }

    @Test
    void limitsThatCouldNotWorkAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new PaperLimits(0, 50, 100, 1, Duration.ofSeconds(30)));
        assertThrows(IllegalArgumentException.class, () -> new PaperLimits(1, 0, 100, 1, Duration.ofSeconds(30)));
        assertThrows(IllegalArgumentException.class, () -> new PaperLimits(1, 50, 0, 1, Duration.ofSeconds(30)));
        // The script takes whole seconds, and 0 would switch its limit off.
        assertThrows(IllegalArgumentException.class, () -> new PaperLimits(1, 50, 100, 1, Duration.ofMillis(900)));
    }
}
