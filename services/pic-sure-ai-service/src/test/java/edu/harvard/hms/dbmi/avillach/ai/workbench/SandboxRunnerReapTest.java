package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxRunnerReapTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = SandboxSessionTest.IMAGE;
    private static final Duration IDLE = Duration.ofMinutes(30);

    static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-15T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    InMemoryViewSink views;
    MutableClock clock;
    SandboxRunner runner;

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(IMAGE);
        bridge = new FakeBridge(runtime);
        views = new InMemoryViewSink(50);
        clock = new MutableClock();
        RunnerConfig config =
            RunnerConfig.defaults(IMAGE, "10001:10001").withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), IDLE);
        runner = new SandboxRunner(
            new ScratchStorage(runtime, IMAGE, "10001:10001"), runtime, bridge, config, new ModelViewGate(ModelViewGate.Limits.defaults()),
            views, clock
        );
        bridge.onReceive = line -> {
            try {
                JsonNode n = JSON.readTree(line);
                if (n.get("type").asText().equals("exec")) {
                    String cell = n.get("cell").asText();
                    bridge.last().emit("{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"ok\"}");
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private void load(String owner) {
        runner.loadData(owner, "q1.csv", new ByteArrayInputStream("patient_id,age\n1,2\n".getBytes(StandardCharsets.UTF_8)));
    }

    private void run(String owner, String conversation) {
        runner.run(owner, conversation, "ok", Duration.ofMillis(200), 3);
    }

    @Test
    void aSessionIdleLongerThanTheTimeoutIsClosedWithEverythingItHeld() {
        load("alice");
        run("alice", "conv");
        clock.advance(IDLE.plusSeconds(1));
        runner.expireIdle();
        assertTrue(runtime.containers.isEmpty());
        assertTrue(runtime.volumes().isEmpty());
        assertEquals(0, views.count("alice"));
    }

    @Test
    void aSessionUsedWithinTheTimeoutIsLeftAlone() {
        load("alice");
        run("alice", "conv");
        clock.advance(IDLE.minusSeconds(1));
        runner.expireIdle();
        assertEquals(1, runtime.volumes().size());
        assertFalse(runtime.containers.isEmpty());
    }

    @Test
    void usingASessionRestartsItsIdleClock() {
        load("alice");
        clock.advance(IDLE.minusSeconds(10));
        run("alice", "conv");
        clock.advance(IDLE.minusSeconds(10));
        runner.expireIdle();
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void aKernelNobodyUsedIsShutDownButTheSessionAndOtherKernelsStay() {
        load("alice");
        run("alice", "old");
        clock.advance(Duration.ofMinutes(20));
        run("alice", "recent");
        clock.advance(Duration.ofMinutes(15));
        runner.expireIdle();
        assertTrue(bridge.last().sent.contains(BridgeProtocol.shutdown("old")));
        assertFalse(bridge.last().sent.contains(BridgeProtocol.shutdown("recent")));
        assertEquals(1, runtime.volumes().size());
        assertTrue(bridge.last().isAlive());
    }

    @Test
    void expiryWithNothingToExpireDoesNotThrow() {
        assertDoesNotThrow(runner::expireIdle);
    }

    @Test
    void theStartUpSweepRemovesALeftoverSandboxAndStrayVolumeAndKeepsLiveOnes() {
        load("alice");
        run("alice", "conv");
        String liveContainer = bridge.last().name;
        runtime.containers.add("sbx-run-ostray");
        runtime.scratch.volumes.add("sbx-scratch-ostray");
        runner.sweep();
        assertEquals(java.util.Set.of(liveContainer), java.util.Set.copyOf(runtime.containers));
        assertEquals(1, runtime.volumes().size());
        assertFalse(runtime.volumes().contains("sbx-scratch-ostray"));
    }

    @Test
    void withNoLiveSessionTheSweepAlsoRemovesALeftoverScratchHelper() {
        runtime.containers.add("sbx-helper-1234");
        runtime.containers.add("unrelated-container");
        runner.sweep();
        assertEquals(java.util.Set.of("unrelated-container"), java.util.Set.copyOf(runtime.containers));
    }

    @Test
    void withALiveSessionTheSweepLeavesScratchHelpersAlone() {
        load("alice");
        runtime.containers.add("sbx-helper-1234");
        runner.sweep();
        assertTrue(runtime.containers.contains("sbx-helper-1234"), "it may be a live session's write in progress");
    }

    @Test
    void aFilteredSweepTouchesOnlyWhatTheFilterAllows() {
        runtime.containers.add("sbx-run-omine");
        runtime.containers.add("sbx-run-oother");
        runtime.containers.add("sbx-helper-1234");
        runtime.scratch.volumes.add("sbx-scratch-omine");
        runtime.scratch.volumes.add("sbx-scratch-oother");
        runner.sweepOnly(id -> id.equals("omine"));
        assertEquals(java.util.Set.of("sbx-run-oother", "sbx-helper-1234"), java.util.Set.copyOf(runtime.containers));
        assertEquals(java.util.Set.of("sbx-scratch-oother"), java.util.Set.copyOf(runtime.volumes()));
    }

    @Test
    void aRuntimeThatCannotBeListedDoesNotStopTheSweepOrThrow() {
        runtime.scratch.volumes.add("sbx-scratch-ostray");
        runtime.failContainerCommands = true;
        assertDoesNotThrow(runner::sweep);
        assertTrue(runtime.volumes().isEmpty(), "the stray volume is still removed");
    }
}
