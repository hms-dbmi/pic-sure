package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxSessionTest {

    static final String IMAGE = "sha256:" + "a".repeat(64);
    static final String NAME = "sbx-run-s1";

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    ScratchStorage scratch;
    RunnerConfig config;
    SandboxSession session;

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(IMAGE);
        bridge = new FakeBridge(runtime);
        scratch = new ScratchStorage(runtime, IMAGE, "10001:10001");
        config = RunnerConfig.defaults(IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30));
        session = new SandboxSession("s1", scratch, runtime, bridge, config);
    }

    private void started() {
        session.prepareVolume();
        session.startContainer();
    }

    private void assertSessionGone() {
        assertTrue(runtime.ran("kill", NAME), "the container was killed");
        assertTrue(runtime.ran("rm", "--force", NAME), "and removed");
        assertTrue(runtime.volumes().isEmpty(), "and the scratch volume deleted");
        assertFalse(session.containerRunning());
        assertTrue(bridge.last().inputClosed || !bridge.last().alive);
    }

    @Test
    void startsFromTheCompiledInSpecAndWaitsForReady() {
        started();
        assertEquals(List.of(SandboxSpec.runArgs(config, "s1", scratch.mountSpec("s1"))), bridge.started);
        assertTrue(session.containerRunning());
        assertEquals(List.of("sbx-scratch-s1"), List.copyOf(runtime.volumes()));
    }

    @Test
    void noReadyWithinTheTimeoutKillsTheSessionAndDeletesTheVolume() {
        bridge.onStart = List.of();
        session.prepareVolume();
        WorkbenchException e = assertThrows(WorkbenchException.class, session::startContainer);
        assertTrue(e.getMessage().contains("did not start"));
        assertSessionGone();
    }

    @Test
    void anythingBeforeReadyKills() {
        bridge.onStart = List.of("{\"type\":\"stream\",\"cell\":\"c\",\"stream\":\"stdout\",\"text\":\"x\"}");
        session.prepareVolume();
        assertThrows(WorkbenchException.class, session::startContainer);
        assertSessionGone();
    }

    @Test
    void aWrongImageIdKillsTheSession() {
        runtime.reportedImageId = "sha256:" + "b".repeat(64);
        session.prepareVolume();
        WorkbenchException e = assertThrows(WorkbenchException.class, session::startContainer);
        assertTrue(e.getMessage().contains("image"));
        assertSessionGone();
    }

    @Test
    void anImageBuiltForAnotherPlatformIsRefusedWithAClearMessage() {
        boolean hostIsArm = System.getProperty("os.arch").toLowerCase().matches("aarch64|arm64");
        runtime.reportedArchitecture = hostIsArm ? "amd64" : "arm64";
        session.prepareVolume();
        WorkbenchException e = assertThrows(WorkbenchException.class, session::startContainer);
        assertTrue(e.getMessage().contains("SBX_PLATFORM"), e.getMessage());
        assertSessionGone();
    }

    @Test
    void aRuntimeThatReportsTheIdWithoutThePrefixStillMatches() {
        runtime.reportedImageId = "a".repeat(64);
        started();
        assertTrue(session.containerRunning());
    }

    @Test
    void aMalformedLineKillsTheSession() {
        started();
        bridge.last().emit("not json");
        assertThrows(WorkbenchException.class, () -> session.next(Duration.ofSeconds(2)));
        assertSessionGone();
    }

    @Test
    void anUnknownTypeKillsTheSession() {
        started();
        bridge.last().emit("{\"type\":\"exec\",\"code\":\"x\"}");
        assertThrows(WorkbenchException.class, () -> session.next(Duration.ofSeconds(2)));
        assertSessionGone();
    }

    @Test
    void anOversizedLineKillsTheSession() {
        started();
        bridge.last().failNextRead(new LineTooLongException());
        assertThrows(WorkbenchException.class, () -> session.next(Duration.ofSeconds(2)));
        assertSessionGone();
    }

    @Test
    void theBridgeEndingMidCellKillsTheSession() {
        started();
        bridge.last().eof();
        assertThrows(WorkbenchException.class, () -> session.next(Duration.ofSeconds(2)));
        assertSessionGone();
    }

    @Test
    void nextReturnsEventsInOrderAndNullWhenNothingArrives() throws Exception {
        started();
        bridge.last().emit("{\"type\":\"done\",\"cell\":\"c1\",\"status\":\"ok\"}");
        assertInstanceOf(BridgeEvent.Done.class, session.next(Duration.ofSeconds(2)));
        assertEquals(null, session.next(Duration.ofMillis(30)));
    }

    @Test
    void killIsIdempotentAndNeverThrowsWhenTheRuntimeFails() {
        started();
        runtime.failContainerCommands = true;
        session.kill("test");
        session.kill("test again");
        assertFalse(session.containerRunning());
        assertTrue(runtime.volumes().isEmpty(), "the volume is still deleted when the container commands fail");
    }

    @Test
    void aKillByAnInterruptedCallerStillCleansUpAndKeepsTheFlag() {
        started();
        Thread.currentThread().interrupt();
        try {
            session.kill("interrupted");
            assertTrue(Thread.currentThread().isInterrupted(), "the caller's flag is restored");
        } finally {
            Thread.interrupted();
        }
        assertSessionGone();
    }

    @Test
    void aContainerThatAppearsAfterItWasRemovedDoesNotKeepTheVolume() {
        started();
        runtime.containerAppearsLate = true;
        session.kill("test");
        assertTrue(runtime.containers.isEmpty(), "the late container is removed too");
        assertTrue(runtime.volumes().isEmpty(), "and the volume it held is deleted");
    }

    @Test
    void sendAfterDeathIsAWorkbenchException() {
        started();
        session.kill("test");
        assertThrows(WorkbenchException.class, () -> session.send("{}"));
    }

    @Test
    void closeSendsShutdownThenRemovesTheContainerAndVolume() {
        started();
        session.close();
        assertEquals(BridgeProtocol.shutdown(null), bridge.last().sent.getLast());
        assertSessionGone();
    }

    @Test
    void closeOnASessionThatNeverStartedStillDeletesTheVolume() {
        session.prepareVolume();
        session.close();
        assertTrue(runtime.volumes().isEmpty());
    }

    @Test
    void aSecondVolumeForTheSameSessionIsRefusedClearly() {
        session.prepareVolume();
        WorkbenchException e =
            assertThrows(WorkbenchException.class, () -> new SandboxSession("s1", scratch, runtime, bridge, config).prepareVolume());
        assertTrue(e.getMessage().contains("already exists"));
    }

    @Test
    void aLauncherFailureIsAWorkbenchExceptionAndCleansUp() {
        bridge.startFailure = new IOException("no runtime");
        session.prepareVolume();
        assertThrows(WorkbenchException.class, session::startContainer);
        assertTrue(runtime.volumes().isEmpty());
    }

    @Test
    void noBridgeOutputReachesAnyLog() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            started();
            bridge.last().emit("{\"type\":\"stream\",\"cell\":\"c1\",\"stream\":\"stdout\",\"text\":\"CANARY-9\"}");
            session.next(Duration.ofSeconds(2));
            bridge.last().emit("CANARY-9 garbage");
            assertThrows(WorkbenchException.class, () -> session.next(Duration.ofSeconds(2)));
        } finally {
            root.detachAppender(appender);
        }
        for (ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains("CANARY"), event.getFormattedMessage());
            assertTrue(event.getThrowableProxy() == null || !event.getThrowableProxy().getMessage().contains("CANARY"));
        }
    }

    @Test
    void theEventQueueIsBoundedSoAFloodFromTheBridgeStaysSmall() throws Exception {
        started();
        String line = "{\"type\":\"stream\",\"cell\":\"c1\",\"stream\":\"stdout\",\"text\":\"x\"}";
        for (int i = 0; i < 1000; i++) {
            bridge.last().emit(line);
        }
        Thread.sleep(200);
        assertTrue(
            bridge.last().toRunner.size() >= 960,
            "the reader kept reading with nobody taking events: " + bridge.last().toRunner.size() + " left"
        );
    }

    @Test
    void aSecondKillWaitsForTheFirstToFinishCleaningUp() throws Exception {
        started();
        runtime.holdKill = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<?> first = pool.submit(() -> session.kill("first"));
            Thread.sleep(100);
            java.util.concurrent.Future<?> second = pool.submit(() -> session.kill("second"));
            Thread.sleep(150);
            boolean returnedEarly = second.isDone();
            runtime.holdKill.countDown();
            first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            second.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(returnedEarly, "the second kill returned while the first was still deleting");
        } finally {
            runtime.holdKill.countDown();
            pool.shutdownNow();
        }
        assertTrue(runtime.volumes().isEmpty());
    }
}
