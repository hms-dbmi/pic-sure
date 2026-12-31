package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses {@code cat} as a stand-in for the runtime: it echoes what it is sent, which is all the launcher's plumbing needs. */
class SandboxLauncherCliTest {

    private static void needCat() {
        assumeTrue(Files.isExecutable(Path.of("/bin/cat")) || Files.isExecutable(Path.of("/usr/bin/cat")));
    }

    @Test
    void roundTripsLinesAndReportsEndOfStream() throws Exception {
        needCat();
        BridgeChannel channel = SandboxLauncher.cli("cat").start(List.of(), 1_000);
        try {
            channel.send("{\"a\":1}");
            channel.send("two");
            assertEquals("{\"a\":1}", channel.readLine());
            assertEquals("two", channel.readLine());
            assertEquals(true, channel.isAlive());
            channel.closeInput();
            assertNull(channel.readLine());
        } finally {
            channel.destroy();
        }
    }

    @Test
    void anOverlongLineIsReportedWithoutBufferingIt() throws Exception {
        needCat();
        BridgeChannel channel = SandboxLauncher.cli("cat").start(List.of(), 100);
        try {
            channel.send("x".repeat(100_000));
            assertThrows(LineTooLongException.class, channel::readLine);
        } finally {
            channel.destroy();
        }
    }

    @Test
    void destroyEndsTheProcess() throws Exception {
        needCat();
        BridgeChannel channel = SandboxLauncher.cli("cat").start(List.of(), 100);
        channel.destroy();
        for (int i = 0; i < 50 && channel.isAlive(); i++) {
            Thread.sleep(20);
        }
        assertFalse(channel.isAlive());
    }

    @Test
    void aMissingRuntimeBinaryIsAnIoException() {
        assertThrows(IOException.class, () -> SandboxLauncher.cli("/no/such/runtime").start(List.of(), 100));
    }

    @Test
    void aCommandThatPrintsPastTheCapIsKilled() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/yes")));
        long start = System.nanoTime();

        // `yes` prints for ever: only killing it at the cap ends the call before the timeout.
        IOException e =
            assertThrows(IOException.class, () -> RuntimeCommands.cli("yes", Duration.ofSeconds(30), 10_000).run(List.of(), null));

        assertTrue(e.getMessage().contains("too much"), e.getMessage());
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(10).toNanos());
    }

    @Test
    void aCommandThatPrintsExactlyTheCapIsKept() throws Exception {
        needCat();

        var result = RuntimeCommands.cli("cat", Duration.ofSeconds(30), 4).run(List.of(), new ByteArrayInputStream("abcd".getBytes()));

        assertEquals("abcd", result.stdout());
    }
}
