package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manual checks that need a real Docker or Podman, run by hand on a machine that has one. Not a test class: Surefire does not pick it up,
 * and no CI job runs it yet. It builds the real {@link RuntimeCommands#cli} and {@link ScratchStorage} (no Spring, no model), runs each
 * check, prints PASS or FAIL for it, and removes every volume and container the run made.
 *
 * The steps to run it are in the service README, under "Real-runtime checks".
 *
 * <p>Properties: {@code sbx.runtime} (default {@code docker}), {@code sbx.image} (default {@code pic-sure-sandbox:local}, the tag
 * {@code sandbox-image/scripts/build-image.sh} gives it; load the tarball with {@code docker load -i sbx-image.tar}), {@code sbx.uid}
 * (default 10001, the sandbox user in the image). Exit code 0 when every check passed, 1 when one failed or left something behind, 2 when
 * there is no runtime or no image.
 *
 * <p>Checks for {@code sbx-runner} go in {@link #CHECKS} as it lands.
 */
public final class SbxRuntimeChecks {

    private static final String RUNTIME = System.getProperty("sbx.runtime", "docker");
    private static final String IMAGE = System.getProperty("sbx.image", "pic-sure-sandbox:local");
    private static final String SANDBOX_UID = System.getProperty("sbx.uid", "10001");
    /** The identity the scratch helpers run as: the sandbox kernel's. */
    private static final String SANDBOX_USER = SANDBOX_UID + ":" + SANDBOX_UID;
    /** Public and tiny; never pulled by the helpers, which is what the hardening check shows (only meaningful with network). */
    private static final String PULL_PROBE_IMAGE = "hello-world:latest";

    private static final List<String> SANDBOX_FLAGS =
        List.of("--rm", "--pull", "never", "--network", "none", "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges");

    /** Set by the shutdown hook when the run is interrupted, so the main thread starts nothing more. */
    private static volatile boolean stopping;
    /** Set once the run has reported, so the exit it then makes does not trigger the interrupt handling. */
    private static volatile boolean finished;

    private interface Check {
        void run(Run run) throws Exception;
    }

    private static final Map<String, Check> CHECKS = new LinkedHashMap<>();
    static {
        CHECKS.put("Scratch lifecycle", SbxRuntimeChecks::scratchLifecycle);
        CHECKS.put("Hardening as run (scratch helper)", SbxRuntimeChecks::hardeningAsRun);
        CHECKS.put("Ownership (helper and sandbox as the same user)", SbxRuntimeChecks::ownership);
    }

    /** One check's view of the runtime. Remembers the sessions it made so they can be swept in any case. */
    private static final class Run {
        final RuntimeCommands runtime = RuntimeCommands.cli(RUNTIME);
        final List<String> sessions = new CopyOnWriteArrayList<>();

        String newSession() {
            String id = "chk-" + UUID.randomUUID().toString().substring(0, 8);
            sessions.add(id);
            return id;
        }

        ScratchStorage storage() {
            return new ScratchStorage(runtime, IMAGE, SANDBOX_USER);
        }

        RuntimeCommands.Result docker(String... args) throws IOException, InterruptedException {
            return runtime.run(List.of(args), null);
        }

        /** The session's volume mounted into a fresh container with the sandbox's flags, as {@code user} (null for the image's own). */
        RuntimeCommands.Result inVolume(String session, String user, String... command) throws IOException, InterruptedException {
            List<String> args = new ArrayList<>(List.of("run"));
            args.addAll(SANDBOX_FLAGS);
            if (user != null) {
                args.addAll(List.of("--user", user));
            }
            args.addAll(List.of("-v", "sbx-scratch-" + session + ":" + ScratchStorage.SANDBOX_PATH, "--entrypoint", command[0], IMAGE));
            args.addAll(List.of(command).subList(1, command.length));
            return runtime.run(args, null);
        }

        List<String> containersUsing(String session) throws IOException, InterruptedException {
            return containersUsing(session, true);
        }

        /** {@code includeStopped} false lists only running containers, the ones {@code exec} can reach. */
        List<String> containersUsing(String session, boolean includeStopped) throws IOException, InterruptedException {
            List<String> ps = includeStopped ? List.of("ps", "-a", "-q") : List.of("ps", "-q");
            List<String> args = new ArrayList<>(ps);
            args.addAll(List.of("--filter", "volume=sbx-scratch-" + session));
            return runtime.run(args, null).stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        }

        /** Removes what the sessions left and returns what could not be removed. */
        synchronized List<String> sweep() {
            List<String> left = new ArrayList<>();
            for (String session : sessions) {
                String volume = "sbx-scratch-" + session;
                try {
                    for (String container : containersUsing(session)) {
                        docker("rm", "--force", container);
                    }
                    docker("volume", "rm", "--force", volume);
                    if (docker("volume", "ls", "--quiet", "--filter", "name=" + volume).stdout().lines().anyMatch(volume::equals)) {
                        left.add("volume " + volume);
                    }
                    for (String container : containersUsing(session)) {
                        left.add("container " + container);
                    }
                } catch (IOException e) {
                    left.add("volume " + volume + " (could not ask the runtime: " + e.getMessage() + ")");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    left.add("volume " + volume + " (interrupted)");
                }
            }
            return left;
        }

        int helperContainerCount() throws IOException, InterruptedException {
            return (int) docker("ps", "-a", "-q", "--filter", "name=sbx-helper-").stdout().lines().filter(s -> !s.isBlank()).count();
        }
    }

    public static void main(String[] args) throws Exception {
        String problem = preflight();
        if (problem != null) {
            System.err.println("Cannot run the checks: " + problem);
            System.exit(2);
        }
        System.out.println("Runtime " + RUNTIME + ", image " + IMAGE + ", sandbox uid " + SANDBOX_UID + "\n");

        List<Run> runs = new CopyOnWriteArrayList<>();
        Thread main = Thread.currentThread();
        // An interrupted run (Ctrl-C) still removes what it made. The hook first stops the main thread, which would otherwise carry on
        // into the next check and make a volume after the sweep, then sweeps what is left, retrying while the runtime finishes
        // removing containers that were killed with the run.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (finished) {
                return;
            }
            stopping = true;
            System.err.println("Interrupted: stopping and removing this run's volumes and containers...");
            main.interrupt();
            try {
                main.join(30_000);
            } catch (InterruptedException ignored) {
                // Sweep anyway.
            }
            List<String> left = List.of();
            for (int attempt = 0; attempt < 5; attempt++) {
                left = new ArrayList<>();
                for (Run run : runs) {
                    left.addAll(run.sweep());
                }
                if (left.isEmpty()) {
                    break;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
            if (left.isEmpty()) {
                System.err.println("Cleaned up.");
            }
            left.forEach(item -> System.err.println("LEFT BEHIND (interrupted): " + item));
        }));

        int failed = 0;
        for (var entry : CHECKS.entrySet()) {
            if (stopping) {
                return; // the hook is cleaning up; exiting here would wait on it
            }
            Run run = new Run();
            runs.add(run);
            String failure = null;
            try {
                entry.getValue().run(run);
            } catch (Throwable t) {
                failure = t instanceof InterruptedException ? "interrupted" : t.getMessage() == null ? t.toString() : t.getMessage();
            } finally {
                List<String> left = run.sweep();
                if (!left.isEmpty()) {
                    failure = (failure == null ? "" : failure + "; ") + "could not remove " + String.join(", ", left);
                }
            }
            if (failure == null) {
                System.out.println("PASS  " + entry.getKey());
            } else {
                failed++;
                System.out.println("FAIL  " + entry.getKey() + "\n      " + failure);
            }
        }
        if (stopping) {
            return;
        }
        finished = true;
        System.out.println("\n" + (CHECKS.size() - failed) + " of " + CHECKS.size() + " passed");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** A message when the runtime or image is missing, so nothing is reported as passed against nothing. */
    private static String preflight() {
        var runtime = RuntimeCommands.cli(RUNTIME);
        try {
            if (runtime.run(List.of("version", "--format", "{{.Server.Version}}"), null).exitCode() != 0) {
                return RUNTIME + " is installed but its server did not answer. Is the daemon or socket up?";
            }
        } catch (IOException e) {
            return "No usable '" + RUNTIME + "' on the path (" + e.getMessage() + "). Set -Dsbx.runtime if it has another name.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Interrupted.";
        }
        try {
            if (runtime.run(List.of("image", "inspect", "--format", "{{.Id}}", IMAGE), null).exitCode() != 0) {
                return "The sandbox image '" + IMAGE
                    + "' is not loaded. Run 'docker load -i sbx-image.tar', or pass -Dsbx.image=<id or tag>.";
            }
        } catch (IOException e) {
            return "Could not look for the image: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Interrupted.";
        }
        return null;
    }

    // ---- checks ----------------------------------------------------------------------------------------------------------------------

    /** Create, write, read back through a second helper, clear except a kept name, delete, and nothing left. */
    private static void scratchLifecycle(Run run) throws Exception {
        var storage = run.storage();
        String session = run.newSession();
        int helpersBefore = run.helperContainerCount();

        storage.create(session);
        require(storage.sessionIds().contains(session), "the new volume is not listed by sessionIds()");
        expectRefused(() -> storage.create(session), "a second create for the same session");

        String cohort = "id,age\n1,40\n2,52\n";
        storage.write(session, "cohort.csv", new ByteArrayInputStream(cohort.getBytes(StandardCharsets.UTF_8)));
        storage.write(session, "notes.txt", new ByteArrayInputStream("cell output".getBytes(StandardCharsets.UTF_8)));
        var read = run.inVolume(session, null, "cat", ScratchStorage.SANDBOX_PATH + "/cohort.csv");
        require(read.exitCode() == 0 && read.stdout().equals(cohort), "the file read back through a second helper differs: " + read);

        storage.write(session, "cohort.csv", new ByteArrayInputStream("replaced\n".getBytes(StandardCharsets.UTF_8)));
        read = run.inVolume(session, null, "cat", ScratchStorage.SANDBOX_PATH + "/cohort.csv");
        require("replaced\n".equals(read.stdout()), "a second write did not replace the file: " + read);

        storage.clearExcept(session, Set.of("cohort.csv"));
        require(
            listing(run, session, null).equals("cohort.csv"), "after clearExcept the volume holds: [" + listing(run, session, null) + "]"
        );

        storage.delete(session);
        storage.delete(session); // a second delete is documented as a no-op (`volume rm --force` ignores a missing volume)
        require(!storage.sessionIds().contains(session), "the volume is still listed after delete");
        require(
            run.docker("volume", "ls", "--quiet", "--filter", "name=sbx-scratch-" + session).stdout().isBlank(),
            "docker volume ls still shows the volume"
        );
        require(run.helperContainerCount() == helpersBefore, "helper containers were left behind (docker ps -a)");
    }

    /** The helper's flags, read from the runtime while a write is holding it open. */
    private static void hardeningAsRun(Run run) throws Exception {
        var storage = run.storage();
        String session = run.newSession();
        storage.create(session);

        var pipeOut = new PipedOutputStream();
        var pipeIn = new PipedInputStream(pipeOut);
        var failure = new AtomicReference<Throwable>();
        // The write blocks on its stdin, so its helper stays up until the pipe closes.
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                storage.write(session, "held.txt", pipeIn);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            pipeOut.write('x');
            pipeOut.flush();
            String container = null;
            for (int i = 0; i < 60 && container == null; i++) {
                container = run.containersUsing(session, false).stream().findFirst().orElse(null);
                if (container == null) {
                    Thread.sleep(500);
                }
            }
            require(
                container != null,
                "no running helper container showed up while the write was open (write: "
                    + (failure.get() == null ? "still running" : failure.get()) + ")"
            );
            // Network and root come from inspect, whose fields are the same on Docker and Podman.
            var inspect = run.docker("inspect", "--format", "{{.HostConfig.NetworkMode}}|{{.HostConfig.ReadonlyRootfs}}", container);
            require(inspect.exitCode() == 0, "inspect of the helper failed");
            String[] f = inspect.stdout().strip().split("\\|", -1);
            require(f.length == 2, "unexpected inspect output: " + inspect.stdout());
            require(f[0].equals("none"), "the helper's network mode is '" + f[0] + "', not none");
            require(f[1].equals("true"), "the helper's root is not read-only");

            // Capabilities and no-new-privileges are read from the kernel, from the helper's own process. Inspect reports them
            // differently per runtime (Podman expands --cap-drop ALL into the list of defaults it dropped).
            var status = run.docker("exec", container, "cat", "/proc/1/status");
            require(status.exitCode() == 0, "could not read the helper's /proc/1/status");
            for (String field : List.of("CapEff", "CapBnd")) {
                long caps = Long.parseUnsignedLong(procField(status.stdout(), field), 16);
                require(caps == 0, "the helper's " + field + " is 0x" + Long.toHexString(caps) + ", not none");
            }
            require("1".equals(procField(status.stdout(), "NoNewPrivs")), "the helper does not have no-new-privileges set");
        } finally {
            pipeOut.close();
            writer.join(30_000);
        }
        require(failure.get() == null, "the held write failed: " + failure.get());

        // No pull: a helper whose image is not local fails and leaves the image absent. Meaningful only with network access.
        if (run.docker("image", "inspect", PULL_PROBE_IMAGE).exitCode() == 0) {
            System.out.println("      (pull probe skipped: " + PULL_PROBE_IMAGE + " is already local)");
            return;
        }
        var probe = new ScratchStorage(run.runtime, PULL_PROBE_IMAGE, SANDBOX_USER);
        try {
            probe.write(session, "probe.txt", new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)));
            throw new AssertionError("a helper ran from an image that is not local");
        } catch (WorkbenchException expected) {
            // The helper refused to start: that is the point.
        }
        require(run.docker("image", "inspect", PULL_PROBE_IMAGE).exitCode() != 0, "the helper pulled " + PULL_PROBE_IMAGE);
    }

    /**
     * A file the helper wrote is readable, and a new one writable, by the sandbox's user; and the helper can clear what that user made,
     * including a 0700 folder, a read-only file, a read-only tree and an unreadable nested folder; and a write over a read-only folder of
     * the same name.
     */
    private static void ownership(Run run) throws Exception {
        var storage = run.storage();
        String session = run.newSession();
        storage.create(session);
        storage.write(session, "cohort.csv", new ByteArrayInputStream("id\n1\n".getBytes(StandardCharsets.UTF_8)));

        String dir = ScratchStorage.SANDBOX_PATH;
        var asSandbox = run.inVolume(
            session, SANDBOX_USER, "sh", "-c",
            "cat " + dir + "/cohort.csv && echo out > " + dir + "/cell.txt && mkdir -m 700 " + dir + "/sub && echo x > " + dir
                + "/sub/f && chmod 400 " + dir + "/cell.txt && mkdir -p " + dir + "/ro/inner " + dir + "/closed/inner && touch " + dir
                + "/ro/inner/f " + dir + "/closed/inner/f && chmod -R a-w " + dir + "/ro && chmod 000 " + dir + "/closed/inner && mkdir -p "
                + dir + "/pub/inner && touch " + dir + "/pub/inner/f && chmod -R a-w " + dir + "/pub"
        );
        require(
            asSandbox.exitCode() == 0,
            "the sandbox user could not read the helper's file and write its own (exit " + asSandbox.exitCode() + ")"
        );
        require(asSandbox.stdout().startsWith("id\n1\n"), "the sandbox user read something else: " + asSandbox.stdout());

        // Publishing over a read-only tree the sandbox left under the file's name.
        storage.write(session, "pub", new ByteArrayInputStream("published".getBytes(StandardCharsets.UTF_8)));
        var published = run.inVolume(session, SANDBOX_USER, "cat", dir + "/pub");
        require(
            published.exitCode() == 0 && "published".equals(published.stdout()),
            "write() did not replace the read-only folder: " + published
        );

        storage.clearExcept(session, Set.of("cohort.csv"));
        String left = listing(run, session, null);
        require(left.equals("cohort.csv"), "after clearExcept the volume holds: [" + left + "]");
        // The kept file is still the helper's, and still readable by the sandbox user.
        var again = run.inVolume(session, SANDBOX_USER, "cat", dir + "/cohort.csv");
        require(again.exitCode() == 0 && again.stdout().equals("id\n1\n"), "the kept file is no longer readable by the sandbox user");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------------------------

    private static String listing(Run run, String session, String user) throws IOException, InterruptedException {
        var result = run.inVolume(session, user, "ls", "-A", ScratchStorage.SANDBOX_PATH);
        require(result.exitCode() == 0, "could not list the volume (exit " + result.exitCode() + ")");
        return result.stdout().strip().replace('\n', ',');
    }

    /** The value of one {@code Name:\tvalue} line of {@code /proc/<pid>/status}. */
    private static String procField(String status, String name) {
        return status.lines().filter(l -> l.startsWith(name + ":")).map(l -> l.substring(name.length() + 1).strip()).findFirst()
            .orElseThrow(() -> new AssertionError("/proc/1/status has no " + name + " line"));
    }

    private static void expectRefused(Runnable action, String what) {
        try {
            action.run();
        } catch (WorkbenchException expected) {
            return;
        }
        throw new AssertionError(what + " was not refused");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private SbxRuntimeChecks() {}
}
