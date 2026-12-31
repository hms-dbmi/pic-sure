package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;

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
 * <p>The runner checks start real sandboxes and remove whatever {@code sbx-run-*} container or {@code sbx-scratch-*} volume appeared during
 * the check. Do not run them while an ai-service is creating sessions on the same runtime: the cleanup could remove one that started in the
 * same moment.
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
        CHECKS.put("Runner: a cell end to end, reading the cohort file by name from /scratch", SbxRuntimeChecks::runnerCellEndToEnd);
        CHECKS.put("Runner: the sandbox as run (flags, limits, user, seccomp)", SbxRuntimeChecks::runnerSandboxAsRun);
        CHECKS.put("Runner: conversations share data not variables; the kernel cap evicts; reset", SbxRuntimeChecks::runnerKernels);
        CHECKS.put(
            "Runner: an ignored interrupt is ended by the kernel shutdown, data kept, nothing left",
            SbxRuntimeChecks::runnerIgnoredInterrupt
        );
        CHECKS.put("Runner: a frozen bridge gets its container killed, nothing left", SbxRuntimeChecks::runnerStoppedBridge);
        CHECKS.put("Runner: a sandbox that cannot start fails cleanly, nothing left", SbxRuntimeChecks::runnerCannotStart);
        CHECKS.put("Runner: restart keeps the folder and its files, drops variables", SbxRuntimeChecks::runnerRestart);
        CHECKS.put(
            "Runner: replay restarts the kernel, clears all but the cohort files and reproduces the output hashes",
            SbxRuntimeChecks::runnerReplay
        );
        CHECKS.put("Runner: a paper is read with a cohort loaded, and the folder is unchanged", SbxRuntimeChecks::runnerPaper);
        CHECKS.put("Runner: the start-up sweep removes this check's leftovers only", SbxRuntimeChecks::runnerSweep);
    }

    /** One check's view of the runtime. Remembers the sessions it made so they can be swept in any case. */
    private static final class Run {
        final RuntimeCommands runtime = RuntimeCommands.cli(RUNTIME);
        final List<String> sessions = new CopyOnWriteArrayList<>();
        /** What the runtime held before this check started, so the cleanup removes only what the check made. */
        final Set<String> volumesBefore;
        final Set<String> containersBefore;

        Run() {
            Set<String> volumes = Set.of();
            Set<String> containers = Set.of();
            try {
                volumes = volumeNames();
                containers = containerNames();
            } catch (IOException e) {
                // The preflight already showed the runtime answers; a later failure surfaces in the check itself.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            volumesBefore = volumes;
            containersBefore = containers;
        }

        Set<String> volumeNames() throws IOException, InterruptedException {
            return Set.copyOf(
                docker("volume", "ls", "--quiet", "--filter", "name=sbx-scratch-").stdout().lines().map(String::strip)
                    .filter(n -> !n.isEmpty()).toList()
            );
        }

        Set<String> containerNames() throws IOException, InterruptedException {
            return Set.copyOf(
                docker("ps", "-a", "--filter", "name=sbx-", "--format", "{{.Names}}").stdout().lines().map(String::strip)
                    .filter(n -> !n.isEmpty()).toList()
            );
        }

        /** Sandbox containers and scratch volumes that appeared since this check started. */
        List<String> newThings() throws IOException, InterruptedException {
            List<String> found = new ArrayList<>();
            for (String name : containerNames()) {
                if (!containersBefore.contains(name)) {
                    found.add("container " + name);
                }
            }
            for (String name : volumeNames()) {
                if (!volumesBefore.contains(name)) {
                    found.add("volume " + name);
                }
            }
            return found;
        }

        /** A runner on the real runtime, with timeouts short enough for the checks. */
        SandboxRunner runner(java.util.function.UnaryOperator<RunnerConfig> tweak, String sandboxImage) {
            RunnerConfig config = tweak.apply(RunnerConfig.defaults(sandboxImage, SANDBOX_USER));
            // The scratch helpers always run from the real image, so a bad sandbox image fails at the sandbox and not at the first load.
            return new SandboxRunner(
                new ScratchStorage(runtime, IMAGE, SANDBOX_USER), runtime,
                WorkbenchConfig.paperRuntime(RUNTIME, new PaperLimits(1_000_000, 50, 100_000, 5, Duration.ofSeconds(30)), 2_000_000),
                SandboxLauncher.cli(RUNTIME), config, new ModelViewGate(ModelViewGate.Limits.defaults()), new InMemoryViewSink(20),
                WorkbenchAudit.none()
            );
        }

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
            try {
                for (String thing : newThings()) {
                    String name = thing.substring(thing.indexOf(' ') + 1);
                    if (thing.startsWith("container ")) {
                        docker("rm", "--force", name);
                    }
                }
                for (String thing : newThings()) {
                    if (thing.startsWith("volume ")) {
                        docker("volume", "rm", "--force", thing.substring("volume ".length()));
                    }
                }
                left.addAll(newThings());
            } catch (IOException e) {
                left.add("(could not ask the runtime what the runner left: " + e.getMessage() + ")");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                left.add("(interrupted)");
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


    // ---- runner checks ---------------------------------------------------------------------------------------------------------------

    private static final String COHORT = "patient_id,age,sex\n1,40,F\n2,52,M\n3,61,F\n";
    private static final Duration CELL = Duration.ofSeconds(60);

    private static InputStream csv() {
        return new ByteArrayInputStream(COHORT.getBytes(StandardCharsets.UTF_8));
    }

    private static String shown(CellResult result) {
        return result.model().content().toString();
    }

    /** Nothing from the check is left in the runtime: no sandbox container, no scratch volume. */
    private static void requireNothingLeft(Run run, String when) throws IOException, InterruptedException {
        List<String> left = run.newThings();
        require(left.isEmpty(), "after " + when + " the runtime still holds " + left);
    }

    private static void runnerCellEndToEnd(Run run) throws Exception {
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            List<String> header = runner.loadData("owner", "q1.csv", csv());
            require(header.equals(List.of("patient_id", "age", "sex")), "loadData returned " + header);
            CellResult result =
                runner.run("owner", "conv", "import os, pandas\nprint(os.getcwd())\nprint(pandas.read_csv('q1.csv').shape)", CELL, 2);
            require(result.outcome() == CellOutcome.SUCCEEDED, "the cell ended " + result.outcome() + ": " + shown(result));
            require(shown(result).contains("/scratch"), "the kernel's working directory is not /scratch: " + shown(result));
            require(shown(result).contains("(3, 3)"), "the cell did not read the cohort file by its relative name: " + shown(result));
            require(result.viewRef() != null, "no view reference came back");
            DataSchema schema = runner.schema("owner");
            require(schema.columns().size() == 3 && schema.columns().getFirst().name().equals("patient_id"), "schema() returned " + schema);
            // A table with the patient-id column is withheld from the model.
            CellResult table = runner.run("owner", "conv", "import pandas\npandas.read_csv('q1.csv')", CELL, 2);
            require(shown(table).contains("withheld"), "a patient-level table was not withheld: " + shown(table));
            runner.close("owner");
            requireNothingLeft(run, "close");
        }
    }

    private static void runnerSandboxAsRun(Run run) throws Exception {
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            runner.loadData("owner", "q1.csv", csv());
            require(runner.run("owner", "conv", "1 + 1", CELL, 2).outcome() == CellOutcome.SUCCEEDED, "the first cell did not run");
            String name =
                run.containerNames().stream().filter(n -> n.startsWith(SandboxSpec.NAME_PREFIX) && !run.containersBefore.contains(n))
                    .findFirst().orElseThrow(() -> new AssertionError("no sandbox container is running"));
            var inspect = run.docker(
                "inspect", "--format",
                "{{.HostConfig.NetworkMode}}|{{.HostConfig.ReadonlyRootfs}}|{{.HostConfig.Memory}}|{{.HostConfig.MemorySwap}}|{{.HostConfig.PidsLimit}}"
                    + "|{{.HostConfig.NanoCpus}}|{{.HostConfig.CpuQuota}}|{{.HostConfig.CpuPeriod}}|{{.Image}}|{{.Config.User}}",
                name
            );
            require(inspect.exitCode() == 0, "inspect of the sandbox failed");
            String[] f = inspect.stdout().strip().split("\\|", -1);
            require(f.length == 10, "unexpected inspect output: " + inspect.stdout());
            require(f[0].equals("none"), "network mode is '" + f[0] + "', not none");
            require(f[1].equals("true"), "the root filesystem is not read-only");
            require(f[2].equals("1073741824") && f[3].equals("1073741824"), "memory/swap are " + f[2] + "/" + f[3] + ", not 1g/1g");
            require(f[4].equals("256"), "the pids limit is " + f[4] + ", not 256");
            boolean oneCpu = f[5].equals("1000000000") || (f[6].equals("100000") && f[7].equals("100000"));
            require(oneCpu, "the CPU limit is not one CPU (nano " + f[5] + ", quota " + f[6] + "/" + f[7] + ")");
            var imageId = run.docker("image", "inspect", "--format", "{{.Id}}", IMAGE).stdout().strip().replaceFirst("^sha256:", "");
            require(f[8].replaceFirst("^sha256:", "").equals(imageId), "the container runs image " + f[8] + ", not " + imageId);
            var mounts = run.docker("inspect", "--format", "{{range .Mounts}}{{.Name}}:{{.Destination}}:{{.RW}} {{end}}", name).stdout();
            require(
                mounts.contains(":" + ScratchStorage.SANDBOX_PATH + ":true"), "the session volume is not mounted read-write: " + mounts
            );
            require(mounts.strip().split(" +").length == 1, "the sandbox has more than the session volume mounted: " + mounts);
            // From the kernel, as for the helper: capabilities, no-new-privileges, seccomp, the user.
            var status = run.docker("exec", name, "cat", "/proc/1/status");
            require(status.exitCode() == 0, "could not read the sandbox's /proc/1/status");
            require(Long.parseUnsignedLong(procField(status.stdout(), "CapEff"), 16) == 0, "the sandbox has effective capabilities");
            require(Long.parseUnsignedLong(procField(status.stdout(), "CapBnd"), 16) == 0, "the sandbox's bounding set is not empty");
            require("1".equals(procField(status.stdout(), "NoNewPrivs")), "no-new-privileges is not set");
            require("2".equals(procField(status.stdout(), "Seccomp")), "seccomp is not in filter mode");
            require(
                status.stdout().lines().anyMatch(l -> l.startsWith("Uid:") && l.contains(SANDBOX_UID)),
                "the sandbox is not running as uid " + SANDBOX_UID
            );
            // A cell sees no network and a small /tmp.
            CellResult net = runner.run(
                "owner", "conv",
                "import socket, shutil\ntry:\n    socket.create_connection(('1.1.1.1', 53), 2)\n    print('CONNECTED')\nexcept OSError:\n    print('no network')\n"
                    + "print(shutil.disk_usage('/tmp').total)",
                CELL, 2
            );
            require(shown(net).contains("no network") && !shown(net).contains("CONNECTED"), "a cell reached the network: " + shown(net));
            require(shown(net).contains("67108864"), "/tmp is not the 64 MiB tmpfs: " + shown(net));
        }
    }

    private static void runnerKernels(Run run) throws Exception {
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            runner.loadData("owner", "q1.csv", csv());
            runner.run("owner", "a", "x = 5", CELL, 2);
            long start = System.nanoTime();
            CellResult b = runner.run("owner", "b", "print(x)", CELL, 2);
            System.out.println("      (second kernel's first cell: " + (System.nanoTime() - start) / 1_000_000 + " ms)");
            require(b.outcome() == CellOutcome.ERRORED && shown(b).contains("NameError"), "conversation b saw a's variable: " + shown(b));
            CellResult data = runner.run("owner", "b", "print(open('q1.csv').readline().strip())", CELL, 2);
            require(shown(data).contains("patient_id,age,sex"), "conversation b cannot read the shared data: " + shown(data));
            require(shown(runner.run("owner", "a", "print(x)", CELL, 2)).contains("5"), "conversation a lost its variable");
            // Past the cap, the least recently used kernel goes and its conversation starts fresh. A new owner, so the cap is met by a new
            // kernel: lowering the cap on an owner who already has two kernels evicts only when the next new kernel arrives.
            runner.loadData("capped", "q1.csv", csv());
            runner.run("capped", "a", "x = 5", CELL, 1);
            runner.run("capped", "b", "y = 1", CELL, 1);
            CellResult fresh = runner.run("capped", "a", "print(x)", CELL, 1);
            require(fresh.outcome() == CellOutcome.ERRORED, "an evicted conversation kept its variable: " + shown(fresh));
            require(
                shown(runner.run("capped", "a", "print(open('q1.csv').readline().strip())", CELL, 1)).contains("patient_id"),
                "eviction lost the data"
            );
            runner.run("owner", "a", "z = 1", CELL, 2);
            runner.run("owner", "b", "w = 2", CELL, 2);
            runner.resetKernel("owner", "a");
            require(runner.run("owner", "a", "print(z)", CELL, 2).outcome() == CellOutcome.ERRORED, "resetKernel kept a's variable");
            require(shown(runner.run("owner", "b", "print(w)", CELL, 2)).contains("2"), "resetKernel of a cleared b's variable");
        }
        requireNothingLeft(run, "the runner closed");
    }

    private static void runnerIgnoredInterrupt(Run run) throws Exception {
        try (
            SandboxRunner runner =
                run.runner(c -> c.withTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofMinutes(30)), IMAGE)
        ) {
            runner.loadData("owner", "q1.csv", csv());
            long start = System.nanoTime();
            CellResult result = runner.run(
                "owner", "conv", "import signal\nsignal.signal(signal.SIGINT, signal.SIG_IGN)\nwhile True:\n    pass",
                Duration.ofSeconds(3), 2
            );
            long seconds = (System.nanoTime() - start) / 1_000_000_000L;
            require(result.outcome() == CellOutcome.TIMED_OUT, "the cell ended " + result.outcome());
            require(seconds >= 3 && seconds < 20, "the cell took " + seconds + " s to be ended");
            CellResult after = runner.run("owner", "conv", "print(open('q1.csv').readline().strip())", CELL, 2);
            require(
                after.outcome() == CellOutcome.SUCCEEDED && shown(after).contains("patient_id"),
                "the cohort file is gone after the timeout: " + shown(after)
            );
            runner.close("owner");
            requireNothingLeft(run, "close after a timeout");
        }
    }

    /**
     * A bridge that answers nothing: the container is paused from outside while a cell runs, so neither the interrupt nor the kernel
     * shutdown is handled. (Model code cannot stop the bridge itself: it is PID 1, and signals from inside the container to PID 1 are
     * ignored unless it handles them.) The runner must kill the container; a paused one is removed with {@code rm --force}.
     */
    private static void runnerStoppedBridge(Run run) throws Exception {
        try (
            SandboxRunner runner =
                run.runner(c -> c.withTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofMinutes(30)), IMAGE)
        ) {
            runner.loadData("owner", "q1.csv", csv());
            // First show the sandbox does start, so the failure below is the freeze and not a sandbox that never ran.
            CellResult warm = runner.run("owner", "conv", "1 + 1", CELL, 2);
            require(warm.outcome() == CellOutcome.SUCCEEDED, "the sandbox did not run a first cell: " + shown(warm));
            String name =
                run.containerNames().stream().filter(n -> n.startsWith(SandboxSpec.NAME_PREFIX) && !run.containersBefore.contains(n))
                    .findFirst().orElseThrow(() -> new AssertionError("no sandbox container is running"));
            AtomicReference<String> pauseFailure = new AtomicReference<>();
            Thread freezer = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(1000);
                    var paused = run.docker("pause", name);
                    if (paused.exitCode() != 0) {
                        pauseFailure.set("pause exited " + paused.exitCode());
                    }
                } catch (Exception e) {
                    pauseFailure.set(String.valueOf(e));
                }
            });
            try {
                runner.run("owner", "conv", "while True:\n    pass", Duration.ofSeconds(3), 2);
                throw new AssertionError("a cell in a frozen container returned a result");
            } catch (WorkbenchException expected) {
                // The runner killed the container.
            } finally {
                freezer.join(10_000);
            }
            require(pauseFailure.get() == null, "could not pause the container: " + pauseFailure.get());
            requireNothingLeft(run, "the hard kill");
            try {
                runner.run("owner", "conv", "1", CELL, 2);
                throw new AssertionError("a run after the kill found a session");
            } catch (WorkbenchException expected) {
                // The data went with the session.
            }
        }
    }

    private static void runnerCannotStart(Run run) throws Exception {
        try (SandboxRunner runner = run.runner(c -> c, "sbx-no-such-image:none")) {
            runner.loadData("owner", "q1.csv", csv());
            try {
                runner.run("owner", "conv", "1", CELL, 2);
                throw new AssertionError("a run started from an image that does not exist");
            } catch (WorkbenchException expected) {
                // With --pull never the runtime refuses to start it.
            }
            requireNothingLeft(run, "a failed start");
        }
    }

    /** The restart verb, which the notebook-download replay uses: variables go, the folder and its files stay, ready arrives again. */
    private static void runnerRestart(Run run) throws Exception {
        var storage = run.storage();
        String session = run.newSession();
        RunnerConfig config = RunnerConfig.defaults(IMAGE, SANDBOX_USER);
        SandboxSession sandbox = new SandboxSession(session, storage, run.runtime, SandboxLauncher.cli(RUNTIME), config);
        try {
            sandbox.prepareVolume();
            storage.write(session, "q1.csv", csv());
            sandbox.startContainer();
            sandbox.runInKernel("conv", "c1", "x = 5", CELL, 2);
            sandbox.runInKernel("other", "c2", "y = 7", CELL, 2);
            sandbox.restartKernel("conv");
            CellRun gone = sandbox.runInKernel("conv", "c3", "print(x)", CELL, 2);
            require(gone.outcome() == CellOutcome.ERRORED, "a variable survived the restart");
            CellRun file = sandbox.runInKernel("conv", "c4", "print(open('q1.csv').readline().strip())", CELL, 2);
            require(file.outcome() == CellOutcome.SUCCEEDED, "the folder's file is gone after the restart");
            CellRun other = sandbox.runInKernel("other", "c5", "print(y)", CELL, 2);
            require(other.outcome() == CellOutcome.SUCCEEDED, "the restart cleared another kernel's variable");
        } finally {
            sandbox.kill("check done");
        }
        requireNothingLeft(run, "kill");
    }

    /**
     * The replay behind notebook-download: from a restarted kernel and a cleared folder, the kept cells give the same output hashes as
     * their first run, a file a dropped cell wrote is gone (so a cell that needed it fails), and the cohort file stays.
     */
    private static void runnerReplay(Run run) throws Exception {
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            runner.loadData("owner", "q1.csv", csv());
            String load = "import pandas\ndf = pandas.read_csv('q1.csv')\nprint(df.shape)";
            String sum = "print(int(df.age.sum()))";
            CellResult one = runner.run("owner", "conv", load, CELL, 2);
            CellResult two = runner.run("owner", "conv", sum, CELL, 2);
            // A cell the model later drops leaves a file in the folder, and a variable in the kernel.
            runner.run("owner", "conv", "open('intermediate.pkl', 'w').write('x')\nstray = 1", CELL, 2);
            require(one.outcome() == CellOutcome.SUCCEEDED && two.outcome() == CellOutcome.SUCCEEDED, "the original cells did not succeed");

            ReplayResult replayed = runner.replay("owner", "conv", List.of(new ReplayCell("c1", load), new ReplayCell("c2", sum)), CELL, 2);
            require(
                replayed.outcomes().equals(List.of(CellOutcome.SUCCEEDED, CellOutcome.SUCCEEDED)), "the replay ended " + replayed.outcomes()
            );
            require(
                replayed.hashes().equals(List.of(one.hashes(), two.hashes())), "a replayed cell's output hash differs from its first run"
            );

            CellResult listing = runner.run("owner", "conv", "import os\nprint(sorted(os.listdir('.')))", CELL, 2);
            require(shown(listing).contains("q1.csv"), "the cohort file is gone after the replay: " + shown(listing));
            require(!shown(listing).contains("intermediate.pkl"), "the dropped cell's file survived the replay: " + shown(listing));
            CellResult variable = runner.run("owner", "conv", "print(stray)", CELL, 2);
            require(variable.outcome() == CellOutcome.ERRORED, "a variable from before the replay survived it");

            // A cell that depended on the dropped cell's file cannot pass a replay.
            runner.run("owner", "conv", "open('intermediate.pkl', 'w').write('x')", CELL, 2);
            ReplayResult dependent =
                runner.replay("owner", "conv", List.of(new ReplayCell("c9", "print(open('intermediate.pkl').read())")), CELL, 2);
            require(dependent.outcomes().equals(List.of(CellOutcome.ERRORED)), "a cell that needed a cleared file passed: " + dependent);
            runner.close("owner");
            requireNothingLeft(run, "close");
        }
    }

    /**
     * The paper scripts through the real {@code exec}, beside a loaded cohort: before them there is no session, after them the data is as
     * it was.
     */
    private static void runnerPaper(Run run) throws Exception {
        PaperLimits limits = new PaperLimits(1_000_000, 50, 100_000, 5, Duration.ofSeconds(30));
        String list = "import os\nprint(sorted((n, os.stat(n).st_size, os.stat(n).st_mtime_ns) for n in os.listdir('.')))";
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            PaperText first = runner.readPaper("owner", pdf("hello paper"), limits);
            require(first.pages().size() == 1 && first.pages().getFirst().contains("hello paper"), "the text read is " + first.pages());

            runner.loadData("owner", "q1.csv", csv());
            CellResult before = runner.run("owner", "conv", list, CELL, 2);
            require(before.outcome() == CellOutcome.SUCCEEDED && shown(before).contains("q1.csv"), "no cohort file: " + shown(before));

            PaperText second = runner.readPaper("owner", pdf("second paper"), limits);
            require(second.pages().getFirst().contains("second paper"), "the text read is " + second.pages());
            try {
                runner.readPaper("owner", "not a pdf".getBytes(StandardCharsets.UTF_8), limits);
                throw new IllegalStateException("a file that is not a PDF was read");
            } catch (PaperException e) {
                require(e.reason() == PaperException.Reason.NOT_PDF, "a file that is not a PDF was refused as " + e.reason());
            }
            byte[] page = runner.renderPaperPage("owner", pdf("a page"), 1, limits);
            require(page.length > 100 && page[1] == 'P', "the page drawn is " + page.length + " bytes");

            CellResult after = runner.run("owner", "conv", list, CELL, 2);
            require(shown(after).equals(shown(before)), "the folder changed: " + shown(before) + " became " + shown(after));
            runner.close("owner");
            requireNothingLeft(run, "close");
        }
    }

    /** A one-page PDF showing {@code text}. */
    private static byte[] pdf(String text) {
        String stream = "BT /F1 12 Tf 72 700 Td (" + text + ") Tj ET";
        List<String> objects = List.of(
            "<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Count 1 /Kids [5 0 R] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length " + stream.length() + " >>\nstream\n" + stream + "\nendstream",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 3 0 R >> >> >>"
        );
        StringBuilder out = new StringBuilder("%PDF-1.4\n");
        StringBuilder xref = new StringBuilder("xref\n0 " + (objects.size() + 1) + "\n0000000000 65535 f \n");
        for (int i = 0; i < objects.size(); i++) {
            xref.append(String.format("%010d 00000 n \n", out.length()));
            out.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int start = out.length();
        out.append(xref).append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n").append(start)
            .append("\n%%EOF\n");
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** The sweep, limited to this check's own leftovers: it must not remove other sandboxes on a shared runtime. */
    private static void runnerSweep(Run run) throws Exception {
        var storage = run.storage();
        String mine = run.newSession();
        storage.create(mine);
        var started = run.docker(
            "run", "-d", "--name", SandboxSpec.containerName(mine), "--pull", "never", "--network", "none", "-v", storage.mountSpec(mine),
            "--entrypoint", "sleep", IMAGE, "300"
        );
        require(started.exitCode() == 0, "could not start a leftover sandbox container for the sweep to find");
        try (SandboxRunner runner = run.runner(c -> c, IMAGE)) {
            runner.sweepOnly(id -> id.equals(mine));
            require(run.newThings().isEmpty(), "the sweep left " + run.newThings());
        }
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
