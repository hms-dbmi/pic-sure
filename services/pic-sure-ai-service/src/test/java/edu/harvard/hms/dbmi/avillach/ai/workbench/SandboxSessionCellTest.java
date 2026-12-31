package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxSessionCellTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofMillis(150);

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    SandboxSession session;

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(SandboxSessionTest.IMAGE);
        bridge = new FakeBridge(runtime);
        RunnerConfig config = RunnerConfig.defaults(SandboxSessionTest.IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30));
        session = new SandboxSession("s1", new ScratchStorage(runtime, SandboxSessionTest.IMAGE, "10001:10001"), runtime, bridge, config);
        session.prepareVolume();
        session.startContainer();
    }

    /** Answers each line the runner sends: {@code type} is exec, interrupt or shutdown. */
    private void bridgeDoes(BiConsumer<String, JsonNode> handler) {
        bridge.onReceive = line -> {
            try {
                JsonNode node = JSON.readTree(line);
                handler.accept(node.get("type").asText(), node);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static String stream(String cell, String text) {
        return JSON.createObjectNode().put("type", "stream").put("cell", cell).put("stream", "stdout").put("text", text).toString();
    }

    private static String done(String cell, String status) {
        return "{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"" + status + "\"}";
    }

    private static String error(String cell, String ename) {
        return "{\"type\":\"error\",\"cell\":\"" + cell + "\",\"ename\":\"" + ename + "\",\"evalue\":\"v\",\"traceback\":[]}";
    }

    private void assertSessionGone() {
        assertTrue(runtime.ran("kill", "sbx-run-s1"));
        assertTrue(runtime.volumes().isEmpty());
        assertFalse(session.containerRunning());
    }

    @Test
    void aSuccessfulCellCollectsItsMessages() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().emit(stream("c1", "hi"));
                bridge.last().emit("{\"type\":\"result\",\"cell\":\"c1\",\"mime\":\"text/plain\",\"body\":\"2\"}");
                bridge.last().emit(done("c1", "ok"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "1+1", TIMEOUT);
        assertEquals(CellOutcome.SUCCEEDED, run.outcome());
        assertEquals(2, run.messages().size());
        assertEquals(new SandboxMessage.Stream("stdout", "hi"), run.messages().getFirst());
        assertFalse(run.kernelEnded());
        assertEquals(BridgeProtocol.exec("conv", "c1", "1+1"), bridge.last().sent.getFirst());
    }

    @Test
    void aCellThatRaisesIsErroredNotAnException() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().emit(error("c1", "ValueError"));
                bridge.last().emit(done("c1", "error"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "raise", TIMEOUT);
        assertEquals(CellOutcome.ERRORED, run.outcome());
        assertEquals("ValueError", assertInstanceOf(SandboxMessage.Error.class, run.messages().getFirst()).ename());
    }

    @Test
    void aTimedOutCellIsInterruptedAndLeavesTheKernelAndDataInPlace() {
        bridgeDoes((type, node) -> {
            if (type.equals("interrupt")) {
                bridge.last().emit(error("c1", "KeyboardInterrupt"));
                bridge.last().emit(done("c1", "error"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "while True: pass", TIMEOUT);
        assertEquals(CellOutcome.TIMED_OUT, run.outcome());
        assertFalse(run.kernelEnded());
        assertEquals(
            List.of(BridgeProtocol.exec("conv", "c1", "while True: pass"), BridgeProtocol.interrupt("conv", "c1")), bridge.last().sent
        );
        assertTrue(session.containerRunning());
        assertEquals(1, runtime.volumes().size(), "the session folder is kept");
    }

    @Test
    void anIgnoredInterruptIsFollowedByShutdownOfThatKernelAlone() {
        bridgeDoes((type, node) -> {
            if (type.equals("shutdown")) {
                bridge.last().emit(done("c1", "error"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "x", TIMEOUT);
        assertEquals(CellOutcome.TIMED_OUT, run.outcome());
        assertTrue(run.kernelEnded());
        assertEquals(
            List.of(BridgeProtocol.exec("conv", "c1", "x"), BridgeProtocol.interrupt("conv", "c1"), BridgeProtocol.shutdown("conv")),
            bridge.last().sent
        );
        assertTrue(session.containerRunning());
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void aBridgeThatIgnoresShutdownToHasItsContainerKilled() {
        WorkbenchException e = assertThrows(WorkbenchException.class, () -> session.runCell("conv", "c1", "x", TIMEOUT));
        assertTrue(e.getMessage().contains("shut down"));
        assertTrue(bridge.last().sent.contains(BridgeProtocol.shutdown("conv")));
        assertSessionGone();
    }

    @Test
    void aForgedDoneInOutputTextDoesNotEndTheCell() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().emit(stream("c1", done("c1", "ok")));
            } else if (type.equals("interrupt")) {
                bridge.last().emit(done("c1", "error"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "print(forged)", TIMEOUT);
        assertEquals(CellOutcome.TIMED_OUT, run.outcome(), "only a real done line ends a cell");
        assertEquals(new SandboxMessage.Stream("stdout", done("c1", "ok")), run.messages().getFirst());
    }

    @Test
    void outputOverTheBudgetIsDroppedAndCountedAndDoneStillArrives() {
        session = restartedWith(200); // each message counts its text plus a fixed overhead (124 here)
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                for (int i = 0; i < 5; i++) {
                    bridge.last().emit(stream("c1", "x".repeat(60)));
                }
                bridge.last().emit(done("c1", "ok"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "x", TIMEOUT);
        assertEquals(CellOutcome.SUCCEEDED, run.outcome());
        assertEquals(2, run.messages().size());
        assertEquals(new SandboxMessage.Stream("stdout", "x".repeat(60)), run.messages().getFirst());
        assertEquals(new SandboxMessage.Stream("stderr", "[output truncated: 496 bytes dropped]"), run.messages().getLast());
    }

    @Test
    void eventsForOtherCellsAreIgnored() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().emit(stream("old", "late output"));
                bridge.last().emit(done("old", "error"));
                bridge.last().emit(stream("c2", "mine"));
                bridge.last().emit(done("c2", "ok"));
            }
        });
        CellRun run = session.runCell("conv", "c2", "x", TIMEOUT);
        assertEquals(List.of(new SandboxMessage.Stream("stdout", "mine")), run.messages());
        assertEquals(CellOutcome.SUCCEEDED, run.outcome());
    }

    @Test
    void aBridgeThatDiesMidCellIsAWorkbenchException() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().eof();
            }
        });
        assertThrows(WorkbenchException.class, () -> session.runCell("conv", "c1", "x", Duration.ofSeconds(2)));
        assertSessionGone();
    }

    private SandboxSession restartedWith(long budget) {
        session.kill("test");
        runtime = new FakeContainerRuntime(SandboxSessionTest.IMAGE);
        bridge = new FakeBridge(runtime);
        RunnerConfig config = RunnerConfig.defaults(SandboxSessionTest.IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30)).withMaxOutputBytes(budget);
        SandboxSession fresh =
            new SandboxSession("s1", new ScratchStorage(runtime, SandboxSessionTest.IMAGE, "10001:10001"), runtime, bridge, config);
        fresh.prepareVolume();
        fresh.startContainer();
        return fresh;
    }

    @Test
    void aFloodOfErrorsIsBoundedAndStillCounted() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                for (int i = 0; i < 50; i++) {
                    bridge.last().emit(error("c1", "ValueError"));
                }
                bridge.last().emit(done("c1", "error"));
            }
        });
        CellRun run = session.runCell("conv", "c1", "x", TIMEOUT);
        assertEquals(CellOutcome.ERRORED, run.outcome());
        assertTrue(run.messages().size() <= 11, "kept " + run.messages().size());
        assertTrue(run.messages().getLast().toString().contains("dropped"));
    }

    @Test
    void aCellThatKeepsPrintingIsStillStoppedAtItsDeadline() {
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                BridgeFakeFlood.start(bridge.last(), stream("c1", "x"));
            }
        });
        assertThrows(WorkbenchException.class, () -> session.runCell("conv", "c1", "while True: print('x')", TIMEOUT));
        assertTrue(bridge.last().sent.contains(BridgeProtocol.interrupt("conv", "c1")));
        assertTrue(bridge.last().sent.contains(BridgeProtocol.shutdown("conv")));
        assertSessionGone();
    }

    @Test
    void emptyMessagesCountAgainstTheOutputBudget() {
        SandboxSession small = restartedWith(1000);
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                for (int i = 0; i < 500; i++) {
                    bridge.last().emit(stream("c1", ""));
                }
                bridge.last().emit(done("c1", "ok"));
            }
        });
        CellRun run = small.runCell("conv", "c1", "x", TIMEOUT);
        assertTrue(run.messages().size() < 50, "kept " + run.messages().size());
    }

    /** Emits one line over and over, as a cell in a print loop does, until the channel is destroyed. */
    private static final class BridgeFakeFlood {
        static void start(FakeBridge.FakeChannel channel, String line) {
            Thread.ofVirtual().start(() -> {
                try {
                    while (channel.alive) {
                        channel.emit(line);
                        Thread.sleep(1);
                    }
                } catch (InterruptedException ignored) {
                    // The test ended.
                }
            });
        }
    }
}
