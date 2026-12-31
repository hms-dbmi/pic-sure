package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The one way a sandbox is started. The flags are compiled in: configuration chooses the image and the numeric limits and nothing else, so
 * no setting can add a mount, a port, a capability or a variable. The container's stdout carries what cells print, so the runtime keeps no
 * log of it.
 */
public final class SandboxSpec {

    /** Prefix of every sandbox container's name, so the start-up sweep can find leftovers and never touch a scratch helper. */
    public static final String NAME_PREFIX = "sbx-run-";

    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    private SandboxSpec() {}

    public static String containerName(String sessionId) {
        if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("The session id must be a plain token.");
        }
        return NAME_PREFIX + sessionId;
    }

    /**
     * @param mountSpec the session volume and where it appears ({@link ScratchStorage#mountSpec})
     * @return the arguments after the runtime binary. The image is last, so the container runs the image's own command (the bridge)
     */
    public static List<String> runArgs(RunnerConfig config, String sessionId, String mountSpec) {
        List<String> args = new ArrayList<>(
            List.of(
                "run", "--rm", "-i", "--name", containerName(sessionId), "--pull", "never", "--log-driver", "none", "--network", "none",
                "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges"
            )
        );
        if (config.seccompProfile() != null) {
            args.addAll(List.of("--security-opt", "seccomp=" + config.seccompProfile()));
        }
        args.addAll(
            List.of(
                "--pids-limit", Integer.toString(config.pidsLimit()), "--memory", config.memory(), "--memory-swap", config.memory(),
                "--cpus", config.cpus(), "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m", "-v", mountSpec, config.image()
            )
        );
        return args;
    }
}
