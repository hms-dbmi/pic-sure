package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxSessionKernelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofMillis(150);

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    SandboxSession session;
    int cells;

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(SandboxSessionTest.IMAGE);
        bridge = new FakeBridge(runtime);
        RunnerConfig config = RunnerConfig.defaults(SandboxSessionTest.IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30))
            .withRestartTimeout(Duration.ofMillis(300));
        session = new SandboxSession("s1", new ScratchStorage(runtime, SandboxSessionTest.IMAGE, "10001:10001"), runtime, bridge, config);
        session.prepareVolume();
        session.startContainer();
        bridgeDoes((type, node) -> {
            if (type.equals("exec")) {
                bridge.last().emit("{\"type\":\"done\",\"cell\":\"" + node.get("cell").asText() + "\",\"status\":\"ok\"}");
            } else if (type.equals("restart")) {
                bridge.last().emit("{\"type\":\"ready\",\"kernel\":\"" + node.get("kernel").asText() + "\"}");
            }
        });
    }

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

    private CellRun run(String conversation, int cap) {
        return session.runInKernel(conversation, "c" + (++cells), "x", TIMEOUT, cap);
    }

    private List<String> sent() {
        return bridge.last().sent;
    }

    @Test
    void aNewKernelPastTheCapShutsDownTheLeastRecentlyUsedOne() {
        run("conv-a", 1);
        run("conv-b", 1);
        assertEquals(
            List.of(BridgeProtocol.exec("conv-a", "c1", "x"), BridgeProtocol.shutdown("conv-a"), BridgeProtocol.exec("conv-b", "c2", "x")),
            sent()
        );
        assertFalse(session.hasKernel("conv-a"));
        assertTrue(session.hasKernel("conv-b"));
    }

    @Test
    void anEvictedConversationGetsAFreshKernelTheNextTimeItRunsCode() {
        run("conv-a", 1);
        run("conv-b", 1);
        run("conv-a", 1);
        assertEquals(BridgeProtocol.shutdown("conv-b"), sent().get(sent().size() - 2), "b is evicted for a to come back");
        assertEquals(BridgeProtocol.exec("conv-a", "c3", "x"), sent().getLast());
        assertTrue(session.hasKernel("conv-a"));
    }

    @Test
    void twoConversationsWithinTheCapShareTheSandboxAndShutNothingDown() {
        run("conv-a", 2);
        run("conv-b", 2);
        assertTrue(sent().stream().noneMatch(line -> line.contains("\"shutdown\"")));
        assertEquals(1, bridge.started.size(), "one container for both");
    }

    @Test
    void aKernelEndedByATimeoutIsForgottenSoItCountsAgainstNothing() {
        bridgeDoes((type, node) -> {
            if (type.equals("shutdown")) {
                bridge.last().emit("{\"type\":\"done\",\"cell\":\"c1\",\"status\":\"error\"}");
            }
        });
        CellRun first = run("conv-a", 1);
        assertEquals(CellOutcome.TIMED_OUT, first.outcome());
        assertTrue(first.kernelEnded());
        assertFalse(session.hasKernel("conv-a"));
    }

    @Test
    void dropKernelShutsItDownAndForgetsItAndIsANoOpWhenAbsent() {
        run("conv-a", 2);
        int before = sent().size();
        session.dropKernel("conv-b");
        assertEquals(before, sent().size(), "nothing sent for a kernel the session does not hold");
        session.dropKernel("conv-a");
        assertEquals(BridgeProtocol.shutdown("conv-a"), sent().getLast());
        assertFalse(session.hasKernel("conv-a"));
    }

    @Test
    void restartKernelWaitsForReadyAndTouchesNoOtherKernel() {
        run("conv-a", 2);
        run("conv-b", 2);
        session.restartKernel("conv-a");
        assertEquals(BridgeProtocol.restart("conv-a"), sent().getLast());
        assertTrue(session.hasKernel("conv-a") && session.hasKernel("conv-b"));
        assertEquals(1, sent().stream().filter(line -> line.contains("\"restart\"")).count());
    }

    @Test
    void aRestartThatNeverSaysReadyKillsTheSession() {
        run("conv-a", 2);
        bridgeDoes((type, node) -> {
        });
        assertThrows(WorkbenchException.class, () -> session.restartKernel("conv-a"));
        assertTrue(runtime.volumes().isEmpty());
    }

    @Test
    void aRestartOfAKernelTheSessionDoesNotHoldIsANoOp() {
        int before = sent().size();
        session.restartKernel("conv-x");
        assertEquals(before, sent().size());
    }

    @Test
    void idleKernelsAreThoseNotUsedSinceTheCutoff() throws Exception {
        run("conv-a", 3);
        Thread.sleep(20);
        Instant cutoff = Instant.now();
        Thread.sleep(20);
        run("conv-b", 3);
        assertEquals(List.of("conv-a"), session.idleKernels(cutoff));
    }

    @Test
    void aBadConversationIdIsRefusedBeforeAnythingIsSent() {
        int before = sent().size();
        for (String bad : List.of("", "a b", "a\"b", "../x", "x".repeat(129), "a\nb")) {
            assertThrows(WorkbenchException.class, () -> run(bad, 2), bad);
        }
        assertEquals(before, sent().size());
    }

    @Test
    void idsThatDifferOnlyByCaseOrPunctuationAreSeparateKernels() {
        run("Conv-A", 5);
        run("conv-a", 5);
        run("conv_a", 5);
        assertTrue(session.hasKernel("Conv-A") && session.hasKernel("conv-a") && session.hasKernel("conv_a"));
    }

    @Test
    void theKernelWorkingDirectoryIsTheMountedScratchFolder() throws Exception {
        List<String> args = bridge.started.getFirst();
        assertTrue(args.contains(scratchMount()), "the volume is mounted at " + ScratchStorage.SANDBOX_PATH);
        assertTrue(args.stream().noneMatch(a -> a.contains("SBX_CWD")), "no override of the bridge's working directory");
        String bridgeSource = Files.readString(Path.of("sandbox-image/bridge/bridge.py"));
        assertTrue(bridgeSource.contains("os.environ.get(\"SBX_CWD\", \"" + ScratchStorage.SANDBOX_PATH + "\")"));
    }

    private String scratchMount() {
        return "sbx-scratch-s1:" + ScratchStorage.SANDBOX_PATH;
    }
}
