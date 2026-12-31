package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScratchStorageTest {

    /** A runtime that keeps volume names in memory and records every command, so no Docker is needed. */
    static class FakeRuntime implements RuntimeCommands {
        final Set<String> volumes = new TreeSet<>();
        final List<List<String>> commands = new ArrayList<>();
        byte[] stdinSeen;
        String lastSha = "";
        boolean corruptChecksum;
        int runExit = 0;
        /** What a helper running the publish script exits with. */
        int publishExit = 0;
        /** How many more {@code volume rm} calls fail, as while a container that is being removed still holds the volume. */
        int volumeInUse;

        @Override
        public Result run(List<String> args, InputStream stdin) throws IOException {
            commands.add(args);
            switch (args.getFirst() + " " + args.get(1)) {
                case "volume create":
                    volumes.add(args.get(2));
                    return new Result(0, "");
                case "volume rm":
                    if (volumeInUse > 0) {
                        volumeInUse--;
                        return new Result(1, "");
                    }
                    volumes.remove(args.getLast());
                    return new Result(0, "");
                case "volume ls":
                    return new Result(0, String.join("\n", volumes) + "\n");
                default:
                    if (args.contains(ScratchStorage.PUBLISH_SCRIPT)) {
                        // Only a publish told "new" refuses a taken name, as the real script does.
                        boolean refuses = publishExit == ScratchStorage.EXISTS_EXIT && args.getLast().equals("new");
                        return new Result(publishExit == ScratchStorage.EXISTS_EXIT && !refuses ? 0 : publishExit, "");
                    }
                    if (stdin != null) {
                        stdinSeen = stdin.readAllBytes();
                        lastSha = sha256(stdinSeen);
                        return new Result(runExit, (corruptChecksum ? "0".repeat(64) : lastSha) + "  " + args.getLast() + "\n");
                    }
                    return new Result(runExit, "");
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @TempDir
    Path dir;

    private FakeRuntime runtime;
    private ScratchStorage storage;

    @BeforeEach
    void setUp() {
        runtime = new FakeRuntime();
        storage = new ScratchStorage(runtime, "sbx-image@sha256:abc", "10001:10001");
    }

    @Test
    void newSessionGetsItsOwnVolumeMountedAtScratch() {
        storage.create("s1");
        storage.create("s2");

        assertEquals(Set.of("sbx-scratch-s1", "sbx-scratch-s2"), runtime.volumes);
        assertEquals("sbx-scratch-s1:/scratch", storage.mountSpec("s1"));
    }

    @Test
    void createForASessionThatAlreadyHasAVolumeIsRefused() {
        storage.create("s1");

        assertThrows(WorkbenchException.class, () -> storage.create("s1"));
        assertEquals(1, runtime.commands.stream().filter(c -> c.get(1).equals("create")).count());
    }

    @Test
    void sessionIdCannotNameAnotherVolumeOrInjectArguments() {
        for (String bad : new String[] {"..", "../x", "a/b", "", " ", "-rf", "a b", "a:b", null}) {
            assertThrows(WorkbenchException.class, () -> storage.create(bad), String.valueOf(bad));
        }
        assertTrue(runtime.commands.isEmpty());
    }

    @Test
    void deleteRemovesTheVolumeAndIsRepeatable() {
        storage.create("s1");
        storage.create("s2");

        storage.delete("s1");
        storage.delete("s1");
        storage.delete("never-existed");

        assertEquals(Set.of("sbx-scratch-s2"), runtime.volumes);
    }

    @Test
    void sessionIdsListsOnlyScratchVolumes() {
        storage.create("s1");
        runtime.volumes.add("someone-elses-volume");

        assertEquals(Set.of("s1"), storage.sessionIds());
    }

    @Test
    void writeFeedsTheFileThroughAHelperWithNoNetworkAndNoPrivileges() {
        storage.create("s1");
        storage.write("s1", "q-1.csv", new ByteArrayInputStream("a,b\n1,2\n".getBytes()));

        var command = runtime.commands.stream().filter(c -> c.contains("-i")).findFirst().orElseThrow();
        assertEquals("a,b\n1,2\n", new String(runtime.stdinSeen));
        assertTrue(
            command.containsAll(
                List.of("--pull", "never", "--network", "none", "--read-only", "--cap-drop", "ALL", "no-new-privileges", "--rm")
            )
        );
        assertTrue(command.containsAll(List.of("--user", "10001:10001")));
        assertFalse(command.contains("--cap-add"));
        assertTrue(command.contains("sbx-scratch-s1:/scratch"));
        assertTrue(command.contains("sbx-image@sha256:abc"));
        assertTrue(command.contains("q-1.csv"));
    }

    @Test
    void writeThatDoesNotReadBackAsSentIsDiscardedAndRefused() {
        storage.create("s1");
        runtime.corruptChecksum = true;

        assertThrows(WorkbenchException.class, () -> storage.write("s1", "q-1.csv", new ByteArrayInputStream("a,b\n".getBytes())));

        var discard = runtime.commands.stream().filter(c -> c.contains(ScratchStorage.DISCARD_SCRIPT)).findFirst().orElseThrow();
        assertTrue(discard.contains("q-1.csv"));
        assertEquals(discard.get(discard.indexOf("--name") + 1), runtime.commands.getLast().getLast());
        assertTrue(runtime.commands.stream().noneMatch(c -> c.contains(ScratchStorage.PUBLISH_SCRIPT)));
        assertTrue(runtime.commands.stream().anyMatch(c -> c.getFirst().equals("rm") && c.contains("--force")));
    }

    @Test
    void writeWhoseSourceFailsPartwayIsDiscarded() {
        storage.create("s1");
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("upstream reset");
            }
        };

        assertThrows(WorkbenchException.class, () -> storage.write("s1", "q-1.csv", broken));

        var discard = runtime.commands.stream().filter(c -> c.contains(ScratchStorage.DISCARD_SCRIPT)).findFirst().orElseThrow();
        assertTrue(discard.contains("q-1.csv"));
        assertEquals(discard.get(discard.indexOf("--name") + 1), runtime.commands.getLast().getLast());
        assertTrue(runtime.commands.stream().noneMatch(c -> c.contains(ScratchStorage.PUBLISH_SCRIPT)));
        assertTrue(discard.contains("sbx-scratch-s1:/scratch"));
    }

    @Test
    void helperUserMustBeANonRootNumericUidAndGid() {
        for (String bad : new String[] {"root", "1000:", "1000", "-1", "0", "0:0", "1000:0", "0:1000", "0 --privileged", "", null}) {
            assertThrows(IllegalArgumentException.class, () -> new ScratchStorage(runtime, "img", bad), String.valueOf(bad));
        }
    }

    @Test
    void writeRefusesNamesThatCouldLeaveTheFolder() {
        for (String bad : new String[] {"../x.csv", "a/b.csv", "", ".hidden", "-x", null}) {
            assertThrows(
                WorkbenchException.class, () -> storage.write("s1", bad, new ByteArrayInputStream(new byte[0])), String.valueOf(bad)
            );
        }
    }

    @Test
    void writeAndClearRefuseASessionWithoutAVolumeInsteadOfLettingRunCreateOne() {
        assertThrows(WorkbenchException.class, () -> storage.write("s1", "q-1.csv", new ByteArrayInputStream(new byte[0])));
        assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", Set.of()));
        assertTrue(runtime.commands.stream().noneMatch(c -> c.getFirst().equals("run")));
    }

    @Test
    void deleteGoesStraightToForcedRemoveWithoutAnInspect() {
        runtime.volumes.add("sbx-scratch-s1");
        storage.delete("s1");

        assertEquals(List.of("volume", "rm", "--force", "sbx-scratch-s1"), runtime.commands.getLast());
    }

    @Test
    void deleteTriesAgainWhileTheRuntimeStillHoldsTheVolume() {
        storage.create("s1");
        runtime.volumeInUse = 2;

        storage.delete("s1");

        assertTrue(runtime.volumes.isEmpty());
    }

    @Test
    void deleteGivesUpOnAVolumeThatStaysInUse() {
        storage.create("s1");
        runtime.volumeInUse = Integer.MAX_VALUE;

        assertThrows(WorkbenchException.class, () -> storage.delete("s1"));

        assertEquals(ScratchStorage.DELETE_ATTEMPTS, runtime.commands.stream().filter(c -> c.get(1).equals("rm")).count());
    }

    @Test
    void helpersKeepNoContainerLog() {
        storage.create("s1");
        storage.write("s1", "q-1.csv", new ByteArrayInputStream(new byte[] {1}));

        for (List<String> command : runtime.commands) {
            if (command.getFirst().equals("run")) {
                int flag = command.indexOf("--log-driver");
                assertTrue(flag > 0 && command.get(flag + 1).equals("none"), command.toString());
            }
        }
    }

    @Test
    void aFailedHelperIsAWorkbenchException() {
        storage.create("s1");
        runtime.runExit = 125;

        assertThrows(WorkbenchException.class, () -> storage.write("s1", "q-1.csv", new ByteArrayInputStream(new byte[0])));
        assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", Set.of()));
    }

    @Test
    void clearRefusesKeptNamesThatCouldNeverMatchInsteadOfDeletingTheFile() {
        storage.create("s1");

        for (String bad : new String[] {"sub/../q-1.csv", "../q-1.csv", ".hidden", ""}) {
            assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", Set.of(bad)), bad);
        }
        var withNull = new java.util.HashSet<String>();
        withNull.add(null);
        assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", withNull));
        assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", null));
        assertTrue(runtime.commands.stream().noneMatch(c -> c.getFirst().equals("run")));
    }

    @Test
    void clearPassesKeptNamesAsArgumentsNotScript() {
        storage.create("s1");
        storage.clearExcept("s1", Set.of("q-1.csv"));

        var command = runtime.commands.getLast();
        assertFalse(command.stream().anyMatch(a -> a.contains("q-1.csv") && a.contains("rm")));
        assertEquals("q-1.csv", command.getLast());
        assertTrue(command.contains(ScratchStorage.CLEAR_SCRIPT));
    }

    private static int runScript(String script, Path dir, String name, String stdin) throws Exception {
        var process = new ProcessBuilder("sh", "-c", script, "sh", dir.toString(), name, "tok-" + name).redirectErrorStream(true).start();
        process.getOutputStream().write(stdin.getBytes());
        process.getOutputStream().close();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    @Test
    void writeScriptsSaveATempFileAndOnlyPublishReplacesAPlantedLinkOrFolder() throws Exception {
        Assumptions.assumeTrue(new ProcessBuilder("sh", "-c", "command -v sha256sum").start().waitFor() == 0, "needs sha256sum");
        Path target = dir.resolve("untouched-target");
        Files.writeString(target, "untouched");
        Files.createSymbolicLink(dir.resolve("q-1.csv"), target);
        Files.createDirectories(dir.resolve("q-2.csv/inner"));
        Files.writeString(dir.resolve("q-3.csv"), "earlier");
        Files.createSymbolicLink(dir.resolve(".part-tok-q-1.csv"), target);
        var noFollow = java.nio.file.LinkOption.NOFOLLOW_LINKS;

        for (String name : new String[] {"q-1.csv", "q-2.csv", "q-3.csv"}) {
            Path destination = dir.resolve(name);
            Object before = Files.isRegularFile(destination, noFollow) ? Files.readString(destination) : "";
            assertEquals(0, runScript(ScratchStorage.WRITE_SCRIPT, dir, name, "cohort"), name);
            assertEquals("cohort", Files.readString(dir.resolve(".part-tok-" + name)));
            assertEquals(before, Files.isRegularFile(destination, noFollow) ? Files.readString(destination) : "", name);

            assertEquals(0, runScript(ScratchStorage.PUBLISH_SCRIPT, dir, name, ""), name);
            assertTrue(Files.isRegularFile(destination, noFollow), name);
            assertEquals("cohort", Files.readString(destination));
            assertFalse(Files.exists(dir.resolve(".part-tok-" + name), noFollow));
        }
        assertEquals("untouched", Files.readString(target));
    }

    @Test
    void publishScriptInNewModeRefusesAnyNameThatIsTakenAndChangesNothing() throws Exception {
        Path target = dir.resolve("target");
        Files.writeString(target, "untouched");
        Files.writeString(dir.resolve("q-1.csv"), "earlier");
        Files.createSymbolicLink(dir.resolve("q-2.csv"), target);
        Files.createDirectories(dir.resolve("q-3.csv"));
        for (String name : new String[] {"q-1.csv", "q-2.csv", "q-3.csv", "q-4.csv"}) {
            Files.writeString(dir.resolve(".part-tok-" + name), "new");
            var process = new ProcessBuilder("sh", "-c", ScratchStorage.PUBLISH_SCRIPT, "sh", dir.toString(), name, "tok-" + name, "new")
                .redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            assertEquals(name.equals("q-4.csv") ? 0 : ScratchStorage.EXISTS_EXIT, process.waitFor(), name);
        }
        assertEquals("earlier", Files.readString(dir.resolve("q-1.csv")));
        assertEquals("untouched", Files.readString(target));
        assertTrue(Files.isSymbolicLink(dir.resolve("q-2.csv")));
        assertTrue(Files.isDirectory(dir.resolve("q-3.csv")));
        assertEquals("new", Files.readString(dir.resolve("q-4.csv")));
    }

    @Test
    void thePublishScriptExitsWithTheCodeJavaWaitsFor() {
        assertTrue(ScratchStorage.PUBLISH_SCRIPT.contains("exit " + ScratchStorage.EXISTS_EXIT));
    }

    @Test
    void writeNewReportsATakenNameAndDropsItsTempFile() {
        storage.create("s1");
        runtime.publishExit = ScratchStorage.EXISTS_EXIT;

        var thrown =
            assertThrows(WorkbenchException.class, () -> storage.writeNew("s1", "q-1.csv", new ByteArrayInputStream("a\n".getBytes())));

        assertTrue(thrown.getMessage().contains("already in the session"), thrown.getMessage());
        var publish = runtime.commands.stream().filter(c -> c.contains(ScratchStorage.PUBLISH_SCRIPT)).findFirst().orElseThrow();
        assertEquals("new", publish.getLast());
        assertTrue(runtime.commands.stream().anyMatch(c -> c.contains(ScratchStorage.DISCARD_SCRIPT)));
    }

    @Test
    void plainWriteStillReplacesAndNeverSendsTheNewFlag() {
        storage.create("s1");
        storage.write("s1", "q-1.csv", new ByteArrayInputStream("a\n".getBytes()));

        var publish = runtime.commands.stream().filter(c -> c.contains(ScratchStorage.PUBLISH_SCRIPT)).findFirst().orElseThrow();
        assertEquals("q-1.csv", publish.get(publish.size() - 2));
    }

    @Test
    void discardScriptDropsOnlyTheTempFile() throws Exception {
        Files.writeString(dir.resolve("q-1.csv"), "earlier");
        Files.writeString(dir.resolve(".part-tok-q-1.csv"), "half");

        assertEquals(0, runScript(ScratchStorage.DISCARD_SCRIPT, dir, "q-1.csv", ""));

        assertEquals("earlier", Files.readString(dir.resolve("q-1.csv")));
        assertFalse(Files.exists(dir.resolve(".part-tok-q-1.csv")));
    }

    @Test
    void writeRefusesMissingContentAndAFailedClearRemovesItsHelper() {
        storage.create("s1");
        assertThrows(WorkbenchException.class, () -> storage.write("s1", "q-1.csv", null));

        runtime.runExit = 125;
        assertThrows(WorkbenchException.class, () -> storage.clearExcept("s1", Set.of()));
        assertTrue(runtime.commands.stream().anyMatch(c -> c.getFirst().equals("rm") && c.contains("--force")));
    }

    @Test
    void cliRefusesATimeoutThatWouldDisableOrInstantlyFireTheWatchdog() {
        for (java.time.Duration bad : new java.time.Duration[] {null, java.time.Duration.ZERO, java.time.Duration.ofSeconds(-1)}) {
            assertThrows(IllegalArgumentException.class, () -> RuntimeCommands.cli("docker", bad));
        }
    }

    @Test
    void cliPropagatesAFailureReadingStdinInsteadOfRunningOnAShortFile() {
        InputStream broken = new InputStream() {
            int sent = 0;

            @Override
            public int read() throws IOException {
                if (sent++ < 3) {
                    return 'a';
                }
                throw new IOException("upstream reset");
            }
        };

        assertThrows(IOException.class, () -> RuntimeCommands.cli("cat").run(List.of(), broken));
    }

    @Test
    void cliTimeoutAlsoReleasesASourceStalledInRead() throws Exception {
        var closed = new java.util.concurrent.CountDownLatch(1);
        InputStream stalled = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                throw new IOException("closed");
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };

        var e = assertThrows(IOException.class, () -> RuntimeCommands.cli("cat", java.time.Duration.ofMillis(300)).run(List.of(), stalled));

        assertTrue(e.getMessage().contains("timed out"));
    }

    @Test
    void cliKillsACommandThatOutlivesItsTimeout() {
        long start = System.nanoTime();

        var e =
            assertThrows(IOException.class, () -> RuntimeCommands.cli("sleep", java.time.Duration.ofMillis(300)).run(List.of("30"), null));

        assertTrue(e.getMessage().contains("timed out"));
        assertTrue(System.nanoTime() - start < java.time.Duration.ofSeconds(10).toNanos());
    }

    @Test
    void cliDoesNotStallOnACommandThatPrintsWhileItIsStillReadingInput() throws Exception {
        byte[] input = new byte[512 * 1024];
        java.util.Arrays.fill(input, (byte) 'x');

        var result = RuntimeCommands.cli("cat", java.time.Duration.ofSeconds(30)).run(List.of(), new ByteArrayInputStream(input));

        assertEquals(0, result.exitCode());
        assertEquals(input.length, result.stdout().length());
    }

    @Test
    void cliCopiesStdinAndReturnsStdout() throws Exception {
        var result = RuntimeCommands.cli("cat").run(List.of(), new ByteArrayInputStream("a,b\n".getBytes()));

        assertEquals(0, result.exitCode());
        assertEquals("a,b\n", result.stdout());
    }

    /** Runs the helper's script itself, against a local folder standing in for the volume. */
    @Test
    void clearScriptKeepsOnlyTheCohortFiles() throws Exception {
        Files.writeString(dir.resolve("q-1.csv"), "cohort");
        Files.writeString(dir.resolve("q-2.csv"), "cohort");
        Files.writeString(dir.resolve("notes.txt"), "cell output");
        Files.writeString(dir.resolve(".hidden"), "cell output");
        Files.writeString(dir.resolve("..dots"), "cell output");
        Files.writeString(dir.resolve("name with space"), "cell output");
        Files.createDirectories(dir.resolve("sub/deeper"));
        Files.writeString(dir.resolve("sub/deeper/x.csv"), "cell output");
        Files.createDirectory(dir.resolve("q-3.csv"));
        Files.createSymbolicLink(dir.resolve("q-4.csv"), dir.resolveSibling("elsewhere"));

        List<String> command = new ArrayList<>(
            List.of("sh", "-c", ScratchStorage.CLEAR_SCRIPT, "sh", dir.toString(), "q-1.csv", "q-2.csv", "q-3.csv", "q-4.csv")
        );
        assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());

        try (var left = Files.list(dir)) {
            assertEquals(Set.of("q-1.csv", "q-2.csv"), left.map(p -> p.getFileName().toString()).collect(Collectors.toSet()));
        }
        assertEquals("cohort", Files.readString(dir.resolve("q-1.csv")));
    }

    /** Publishing over a read-only tree the kernel left under the file's name must also work: the helper has no capability to override. */
    @Test
    void publishScriptReplacesAFolderThatIsNotWritable() throws Exception {
        Files.createDirectories(dir.resolve("report.csv/inner"));
        Files.writeString(dir.resolve("report.csv/inner/f"), "x");
        Files.writeString(dir.resolve(".part-t1"), "new");
        assertTrue(dir.resolve("report.csv/inner").toFile().setWritable(false));
        assertTrue(dir.resolve("report.csv").toFile().setWritable(false));
        Assumptions.assumeFalse(Files.isWritable(dir.resolve("report.csv")), "needs a user that modes apply to");

        try {
            List<String> command = List.of("sh", "-c", ScratchStorage.PUBLISH_SCRIPT, "sh", dir.toString(), "report.csv", "t1");
            assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());
            assertEquals("new", Files.readString(dir.resolve("report.csv")));
        } finally {
            new ProcessBuilder("chmod", "-R", "u+rwX", dir.toString()).inheritIO().start().waitFor();
        }
    }

    /** Without capabilities the helper is only the owner, so a tree the kernel made read-only or unsearchable needs a chmod first. */
    @Test
    void clearScriptRemovesTreesThatAreNotWritableOrReadable() throws Exception {
        Files.createDirectories(dir.resolve("ro/inner"));
        Files.writeString(dir.resolve("ro/inner/f"), "x");
        Files.writeString(dir.resolve("keep.csv"), "cohort");
        Files.createDirectories(dir.resolve("closed/inner"));
        Files.writeString(dir.resolve("closed/inner/f"), "x");
        assertTrue(dir.resolve("ro/inner").toFile().setWritable(false));
        assertTrue(dir.resolve("ro").toFile().setWritable(false));
        Files.setPosixFilePermissions(dir.resolve("closed/inner"), Set.of());
        Files.createDirectories(dir.resolve("top"));
        Files.writeString(dir.resolve("top/f"), "x");
        Files.setPosixFilePermissions(dir.resolve("top"), Set.of());
        // Root ignores the modes, and the test would then pass without the script's chmod.
        Assumptions.assumeFalse(Files.isWritable(dir.resolve("ro")), "needs a user that modes apply to");

        List<String> command = new ArrayList<>(List.of("sh", "-c", ScratchStorage.CLEAR_SCRIPT, "sh", dir.toString(), "keep.csv"));
        try {
            assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());

            try (var left = Files.list(dir)) {
                assertEquals(Set.of("keep.csv"), left.map(p -> p.getFileName().toString()).collect(Collectors.toSet()));
            }
        } finally {
            // A failing script leaves unremovable trees for the TempDir cleanup, which would bury the real failure.
            new ProcessBuilder("chmod", "-R", "u+rwX", dir.toString()).start().waitFor();
        }
    }

    /** The chmod pass must stay inside the scratch folder: a link the sandbox planted in an undeletable tree is not followed out of it. */
    @Test
    void clearScriptDoesNotChmodThroughLinks() throws Exception {
        Path outside = Files.createDirectory(dir.resolveSibling("outside-" + dir.getFileName()));
        Files.writeString(outside.resolve("secret"), "x");
        Files.setPosixFilePermissions(outside, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        Files.createDirectories(dir.resolve("ro/inner"));
        Files.createSymbolicLink(dir.resolve("ro/inner/link"), outside);
        assertTrue(dir.resolve("ro/inner").toFile().setWritable(false));
        assertTrue(dir.resolve("ro").toFile().setWritable(false));
        Assumptions.assumeFalse(Files.isWritable(dir.resolve("ro")), "needs a user that modes apply to");

        try {
            List<String> command = List.of("sh", "-c", ScratchStorage.CLEAR_SCRIPT, "sh", dir.toString());
            assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());

            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE), Files.getPosixFilePermissions(outside));
            assertTrue(Files.exists(outside.resolve("secret")));
            try (var left = Files.list(dir)) {
                assertEquals(0, left.count());
            }
        } finally {
            new ProcessBuilder("chmod", "-R", "u+rwX", dir.toString(), outside.toString()).inheritIO().start().waitFor();
            Files.deleteIfExists(outside.resolve("secret"));
            Files.deleteIfExists(outside);
        }
    }
}
