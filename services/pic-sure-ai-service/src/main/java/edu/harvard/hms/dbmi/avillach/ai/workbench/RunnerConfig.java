package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.Objects;

/**
 * Everything about how the runner starts and watches a sandbox that is not fixed in {@link SandboxSpec}. Every limit is a default to tune
 * once real runs and the BDC host show what fits.
 *
 * @param image the pinned sandbox image, by image ID ({@code sha256:...}) since a loaded tarball has no registry digest
 * @param helperUser {@code uid:gid} the scratch helpers run as: the sandbox kernel's
 * @param readyTimeout how long a started sandbox has to say {@code ready}
 * @param restartTimeout how long a kernel restart has to say {@code ready} again; a kernel start is slower than the container's
 * @param killGrace how long a cell has to end after each step of the escalation: after {@code interrupt}, then after
 *        {@code shutdown{kernel}}
 * @param idleTimeout how long a session or a kernel may go unused
 * @param maxLineBytes the longest line from the bridge: sized for the largest allowed PNG as base64
 * @param pidsLimit the sandbox's process limit
 * @param memory the sandbox's memory limit, also its swap limit so it cannot swap
 * @param cpus the sandbox's CPU limit
 * @param seccompProfile path of a seccomp profile for the runtime to load, or null for the runtime's default profile
 * @param gateLimits what the model may see of a run
 * @param maxOutputBytes the most bridge output kept for one cell; the rest is dropped and counted
 */
public record RunnerConfig(
    String image, String helperUser, Duration readyTimeout, Duration restartTimeout, Duration killGrace, Duration idleTimeout,
    int maxLineBytes, int pidsLimit, String memory, String cpus, String seccompProfile, ModelViewGate.Limits gateLimits, long maxOutputBytes
) {

    public RunnerConfig {
        if (image == null || image.isBlank()) {
            throw new IllegalArgumentException("The sandbox image must be set.");
        }
        requireImageName(image);
        Objects.requireNonNull(helperUser);
        Objects.requireNonNull(readyTimeout);
        Objects.requireNonNull(restartTimeout);
        Objects.requireNonNull(killGrace);
        Objects.requireNonNull(idleTimeout);
        Objects.requireNonNull(memory);
        Objects.requireNonNull(cpus);
        Objects.requireNonNull(gateLimits);
        if (maxLineBytes < 1 || pidsLimit < 1 || maxOutputBytes < 1) {
            throw new IllegalArgumentException("Line, pid and output limits must be positive.");
        }
    }

    public static RunnerConfig defaults(String image, String helperUser) {
        return new RunnerConfig(
            image, helperUser, Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofSeconds(5), Duration.ofMinutes(30),
            8 * 1024 * 1024, 256, "1g", "1.0", null, ModelViewGate.Limits.defaults(), 16L * 1024 * 1024
        );
    }

    public RunnerConfig withSeccompProfile(String path) {
        return new RunnerConfig(
            image, helperUser, readyTimeout, restartTimeout, killGrace, idleTimeout, maxLineBytes, pidsLimit, memory, cpus, path,
            gateLimits, maxOutputBytes
        );
    }

    public RunnerConfig withTimeouts(Duration ready, Duration grace, Duration idle) {
        return new RunnerConfig(
            image, helperUser, ready, restartTimeout, grace, idle, maxLineBytes, pidsLimit, memory, cpus, seccompProfile, gateLimits,
            maxOutputBytes
        );
    }

    public RunnerConfig withRestartTimeout(Duration restart) {
        return new RunnerConfig(
            image, helperUser, readyTimeout, restart, killGrace, idleTimeout, maxLineBytes, pidsLimit, memory, cpus, seccompProfile,
            gateLimits, maxOutputBytes
        );
    }

    public RunnerConfig withMaxOutputBytes(long bytes) {
        return new RunnerConfig(
            image, helperUser, readyTimeout, restartTimeout, killGrace, idleTimeout, maxLineBytes, pidsLimit, memory, cpus, seccompProfile,
            gateLimits, bytes
        );
    }

    /** Refuses an image string that a container runtime could take for a flag, since it is placed among the run arguments. */
    static void requireImageName(String image) {
        if (
            image == null || image.isBlank() || image.startsWith("-")
                || image.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
        ) {
            throw new IllegalArgumentException("The sandbox image is not an image name or id.");
        }
    }
}
