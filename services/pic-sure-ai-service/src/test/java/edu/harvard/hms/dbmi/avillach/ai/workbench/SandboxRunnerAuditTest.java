package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import edu.harvard.hms.dbmi.avillach.ai.audit.AuditCapture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The audit events of the runner: one per cell, and one for each session's open and close. */
class SandboxRunnerAuditTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = SandboxSessionTest.IMAGE;
    private static final String CANARY = "CANARY-patient-value";
    private static final Duration CELL = Duration.ofMillis(200);

    private final AuditCapture capture = new AuditCapture();
    private final SandboxRunnerReapTest.MutableClock clock = new SandboxRunnerReapTest.MutableClock();
    private SandboxRunner runner;
    private FakeBridge bridge;

    @BeforeEach
    void setUp() {
        FakeContainerRuntime runtime = new FakeContainerRuntime(IMAGE);
        bridge = new FakeBridge(runtime);
        RunnerConfig config = RunnerConfig.defaults(IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30));
        runner = new SandboxRunner(
            new ScratchStorage(runtime, IMAGE, "10001:10001"), runtime, runtime, bridge, config,
            new ModelViewGate(ModelViewGate.Limits.defaults()), new InMemoryViewSink(50), clock, capture.audit
        );
        bridge.onReceive = this::answer;
    }

    /** Cells holding "fail" raise an error that quotes the canary; "die" ends the bridge; the rest print the canary. */
    private void answer(String line) {
        try {
            JsonNode message = JSON.readTree(line);
            if (message.path("type").asText().equals("restart")) {
                bridge.last().emit("{\"type\":\"ready\",\"kernel\":\"" + message.path("kernel").asText() + "\"}");
            }
            if (!message.path("type").asText().equals("exec")) {
                return;
            }
            String cell = message.get("cell").asText();
            String code = message.get("code").asText();
            if (code.contains("die")) {
                bridge.last().eof();
            } else if (code.contains("fail")) {
                bridge.last().emit(
                    "{\"type\":\"error\",\"cell\":\"" + cell + "\",\"ename\":\"ValueError\",\"evalue\":\"" + CANARY + "\",\"traceback\":[]}"
                );
                bridge.last().emit("{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"error\"}");
            } else {
                bridge.last().emit("{\"type\":\"stream\",\"cell\":\"" + cell + "\",\"stream\":\"stdout\",\"text\":\"" + CANARY + "\"}");
                bridge.last().emit("{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"ok\"}");
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void load() {
        runner.loadData(
            "user:u1", "q1.csv", new ByteArrayInputStream(("patient_id,name\n1," + CANARY + "\n").getBytes(StandardCharsets.UTF_8))
        );
    }

    private CellResult run(String code) {
        return runner.run("user:u1", "conv", code, CELL, 3);
    }

    private String closeReason() {
        assertEquals(1, capture.of("workbench.session.close").size(), capture.actions().toString());
        return (String) capture.of("workbench.session.close").getFirst().getMetadata().get("reason");
    }

    @Test
    void eachCellGivesOneEventNamingItsSessionAndHowItEnded() {
        load();
        CellResult ok = run("print(1)");
        CellResult failed = run("fail");

        List<Map<String, Object>> cells = capture.of("workbench.cell.run").stream().map(event -> event.getMetadata()).toList();
        assertEquals(2, cells.size());
        assertEquals(ok.cellId(), cells.get(0).get("cell_id"));
        assertEquals("succeeded", cells.get(0).get("status"));
        assertEquals((long) CANARY.length(), cells.get(0).get("output_bytes"));
        assertEquals(failed.cellId(), cells.get(1).get("cell_id"));
        assertEquals("errored", cells.get(1).get("status"));
        assertEquals("ValueError", cells.get(1).get("exception_type"));
        Object session = capture.of("workbench.session.open").getFirst().getMetadata().get("workbench_session");
        assertEquals(session, cells.get(0).get("workbench_session"));
        assertEquals(session, runner.sessionId("user:u1").orElseThrow());
    }

    @Test
    void aCellTheSandboxDiedInIsStillRecordedAndEndsTheSession() {
        load();

        assertThrows(WorkbenchException.class, () -> run("die"));

        assertEquals("failed", capture.of("workbench.cell.run").getFirst().getMetadata().get("status"));
        assertEquals("failed", closeReason());
    }

    @Test
    void aReplayRecordsEachCellItRuns() {
        load();
        run("print(1)");

        runner.replay("user:u1", "conv", List.of(new ReplayCell("c1", "print(1)"), new ReplayCell("c2", "print(2)")), CELL, 3);

        assertEquals(2, capture.of("workbench.cell.replay").size());
        assertEquals(1, capture.of("workbench.cell.run").size());
    }

    @Test
    void openingAndClosingASessionGiveOneEventEachWithTheUserAndTheReason() {
        load();
        load2();
        runner.close("user:u1");
        runner.close("user:u1");

        assertEquals(List.of("workbench.session.open", "workbench.session.close"), capture.actions());
        assertEquals("u1", capture.events.getLast().getMetadata().get("user_id"));
        assertEquals("requested", closeReason());
    }

    private void load2() {
        runner.loadData("user:u1", "q2.csv", new ByteArrayInputStream("patient_id\n1\n".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void anIdleSessionsCloseSaysSo() {
        load();
        clock.advance(Duration.ofMinutes(31));
        runner.expireIdle();
        assertEquals("idle", closeReason());
    }

    @Test
    void aCloseForDroppedConversationsSaysSo() {
        load();
        runner.close("user:u1", CloseReason.CONVERSATIONS_DROPPED);
        assertEquals("conversations_dropped", closeReason());
    }

    @Test
    void aShutdownsCloseSaysSo() {
        load();
        runner.closeAll();
        assertEquals("shutdown", closeReason());
    }

    @Test
    void closingWithNoSessionRecordsNothing() {
        runner.close("user:u1");
        assertTrue(capture.events.isEmpty());
    }

    @Test
    void noValueFromTheCodeTheErrorOrTheDataReachesAnEventOrALogLineAtAnyLevel() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level before = root.getLevel();
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        root.addAppender(lines);
        root.setLevel(Level.TRACE);
        try {
            load();
            run("print('" + CANARY + "')");
            run("fail('" + CANARY + "')");
            assertThrows(WorkbenchException.class, () -> run("die('" + CANARY + "')"));
        } finally {
            root.setLevel(before);
            root.detachAppender(lines);
        }

        assertEquals(3, capture.of("workbench.cell.run").size());
        assertFalse(capture.json().contains(CANARY), capture.json());
        for (ILoggingEvent line : lines.list) {
            assertFalse(line.getFormattedMessage().contains(CANARY), line.getFormattedMessage());
        }
    }
}
