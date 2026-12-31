package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * A runtime for the runner's tests: volumes and scratch helpers behave as in {@link ScratchStorageTest.FakeRuntime}, and the container
 * commands the runner uses ({@code kill}, {@code rm}, {@code inspect}, {@code ps}) are recorded and answered here.
 */
class FakeContainerRuntime implements RuntimeCommands {

    final ScratchStorageTest.FakeRuntime scratch = new ScratchStorageTest.FakeRuntime();
    final List<List<String>> commands = new CopyOnWriteArrayList<>();
    /** Containers the fake considers alive; the launcher fake adds to it. */
    final Set<String> containers = new CopyOnWriteArraySet<>();
    /** What {@code inspect} says the container's image is; null means the configured image. */
    volatile String reportedImageId;
    volatile boolean failContainerCommands;
    /** What {@code image inspect} says the image's architecture is; null means this JVM's, so tests pass on any machine. */
    volatile String reportedArchitecture;
    /** When set, a {@code kill} command waits for it, so a test can hold a cleanup half done. */
    volatile java.util.concurrent.CountDownLatch holdKill;
    /** The runtime was still creating the container: the first {@code rm} finds none, and it then holds the volume until it is removed. */
    volatile boolean containerAppearsLate;
    /** Answers {@code exec} with the command's stdin. Default: the container runtime knows no such command. */
    volatile Exec onExec = (args, stdin) -> new Result(126, "");
    private final String configuredImage;

    /** What a command run inside a live container does. */
    interface Exec {
        Result run(List<String> args, byte[] stdin) throws IOException, InterruptedException;
    }

    FakeContainerRuntime(String configuredImage) {
        this.configuredImage = configuredImage;
    }

    @Override
    public Result run(List<String> args, InputStream stdin) throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) { // as a real process wait does
            throw new InterruptedException();
        }
        commands.add(List.copyOf(args));
        String verb = args.getFirst();
        if (verb.equals("image") && args.contains("{{.Architecture}}")) {
            return new Result(0, (reportedArchitecture == null ? System.getProperty("os.arch") : reportedArchitecture) + "\n");
        }
        if (verb.equals("exec")) {
            if (args.stream().noneMatch(containers::contains)) {
                return new Result(1, "");
            }
            return onExec.run(List.copyOf(args), stdin == null ? new byte[0] : stdin.readAllBytes());
        }
        boolean containerCommand = verb.equals("kill") || verb.equals("inspect") || verb.equals("ps")
            || (verb.equals("rm") && (args.getLast().startsWith(SandboxSpec.NAME_PREFIX) || args.getLast().startsWith("sbx-helper-")));
        if (!containerCommand) {
            return scratch.run(args, stdin);
        }
        if (failContainerCommands) {
            throw new IOException("runtime unavailable");
        }
        switch (verb) {
            case "kill", "rm" -> {
                if (verb.equals("kill") && holdKill != null) {
                    holdKill.await();
                }
                if (verb.equals("rm") && containerAppearsLate) {
                    containerAppearsLate = false;
                    containers.add(args.getLast());
                    scratch.volumeInUse = Integer.MAX_VALUE;
                    return new Result(0, "");
                }
                containers.remove(args.getLast());
                if (verb.equals("rm")) {
                    scratch.volumeInUse = 0;
                }
                return new Result(0, "");
            }
            case "inspect" -> {
                return new Result(0, (reportedImageId == null ? configuredImage : reportedImageId) + "\n");
            }
            default -> {
                return new Result(0, String.join("\n", containers) + "\n");
            }
        }
    }

    boolean ran(String... args) {
        return commands.contains(List.of(args));
    }

    Set<String> volumes() {
        return scratch.volumes;
    }
}
