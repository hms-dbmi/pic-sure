package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxSpecTest {

    private static final String IMAGE = "sha256:" + "a".repeat(64);
    private final RunnerConfig config = RunnerConfig.defaults(IMAGE, "10001:10001");

    private List<String> args() {
        return SandboxSpec.runArgs(config, "s1", "sbx-scratch-s1:/scratch");
    }

    private void assertFlag(List<String> args, String... flagAndValue) {
        for (int i = 0; i + flagAndValue.length <= args.size(); i++) {
            if (args.subList(i, i + flagAndValue.length).equals(List.of(flagAndValue))) {
                return;
            }
        }
        throw new AssertionError("Missing " + List.of(flagAndValue) + " in " + args);
    }

    @Test
    void runArgsContainEveryIsolationFlag() {
        List<String> args = args();
        assertEquals("run", args.getFirst());
        assertFlag(args, "--pull", "never");
        assertFlag(args, "--network", "none");
        assertTrue(args.contains("--read-only"));
        assertFlag(args, "--cap-drop", "ALL");
        assertFlag(args, "--security-opt", "no-new-privileges");
        assertFlag(args, "--log-driver", "none");
        assertFlag(args, "--pids-limit", "256");
        assertFlag(args, "--memory", "1g");
        assertFlag(args, "--memory-swap", "1g");
        assertFlag(args, "--cpus", "1.0");
        assertFlag(args, "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m");
        assertFlag(args, "-v", "sbx-scratch-s1:/scratch");
        assertTrue(args.contains("-i"));
        assertTrue(args.contains("--rm"));
        assertFlag(args, "--name", "sbx-run-s1");
        assertEquals(IMAGE, args.getLast(), "the image is last, so the command is the image's own");
    }

    @Test
    void aSeccompProfileIsAddedWhenConfigured() {
        RunnerConfig withProfile = config.withSeccompProfile("/etc/sbx/seccomp.json");
        assertFlag(SandboxSpec.runArgs(withProfile, "s1", "m:/scratch"), "--security-opt", "seccomp=/etc/sbx/seccomp.json");
    }

    @Test
    void noMountPortEnvPrivilegeOrDeviceBeyondTheSpec() {
        List<String> args = args();
        assertEquals(1, args.stream().filter("-v"::equals).count());
        for (
            String banned : List
                .of("-p", "--publish", "--privileged", "-e", "--env", "--env-file", "--device", "--cap-add", "--network=host")
        ) {
            assertFalse(args.contains(banned), banned);
        }
    }

    @Test
    void containerNameRejectsAnUnsafeSessionId() {
        assertEquals("sbx-run-abc_1", SandboxSpec.containerName("abc_1"));
        assertThrows(IllegalArgumentException.class, () -> SandboxSpec.containerName("a b"));
        assertThrows(IllegalArgumentException.class, () -> SandboxSpec.containerName("../x"));
        assertThrows(IllegalArgumentException.class, () -> SandboxSpec.containerName(null));
    }

    @Test
    void defaultsMatchTheStory() {
        assertEquals(Duration.ofSeconds(10), config.readyTimeout());
        assertEquals(Duration.ofSeconds(5), config.killGrace());
        assertTrue(config.maxLineBytes() > 2_000_000 * 4 / 3, "room for the largest PNG as base64");
    }

    @Test
    void blankImageIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> RunnerConfig.defaults(" ", "10001:10001"));
    }

    @Test
    void anImageThatCouldPassAsAFlagIsRefused() {
        for (String image : List.of("--privileged", "-v/:/host", "img --privileged", "img\n--privileged")) {
            assertThrows(IllegalArgumentException.class, () -> RunnerConfig.defaults(image, "10001:10001"), image);
        }
        RunnerConfig.defaults("sha256:" + "a".repeat(64), "10001:10001");
    }
}
