package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One owner's sandbox: a scratch volume, the container started from the compiled-in spec, and a reader thread that checks every line the
 * bridge sends. The bridge is hostile, so a line that is malformed, too long or of an unknown type, a sandbox that is not the pinned image,
 * or one that does not say {@code ready} in time ends the session: the container is killed and the volume deleted. Nothing the bridge says
 * is logged; log lines carry the session id and a fixed reason.
 *
 * <p>Not thread-safe for callers: the runner serializes use of one session. {@link #kill} may come from any thread, including the reader.
 */
final class SandboxSession {

    private static final Logger LOG = LoggerFactory.getLogger(SandboxSession.class);
    private static final String STOPPED = "The analysis sandbox stopped.";
    private static final Pattern IMAGE_ID = Pattern.compile("(sha256:)?[0-9a-f]{12,64}");
    private static final Pattern KERNEL_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Object DEAD = new Object();
    /**
     * Events waiting for the caller. Few, because each can be a whole line cap long: when full the reader waits, so the bridge's pipe fills
     * and a flood of output is slowed, not stored.
     */
    private static final int QUEUE_CAPACITY = 16;
    /** Errors kept for one cell; more are dropped and counted, so a flood of them cannot grow without bound. */
    private static final int MAX_ERRORS_KEPT = 10;
    /** Counted for every message on top of its content, so a flood of empty ones is bounded too. */
    private static final int MESSAGE_OVERHEAD = 64;

    private final String sessionId;
    private final ScratchStorage scratch;
    private final RuntimeCommands runtime;
    private final SandboxLauncher launcher;
    private final RunnerConfig config;
    private final BridgeProtocol protocol;
    private final Clock clock;
    private final KernelRegistry kernels = new KernelRegistry();
    private final BlockingQueue<Object> events = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean dead = new AtomicBoolean();
    /** Counted down when the first {@link #kill} has finished cleaning up, so a later caller returns only once everything is gone. */
    private final java.util.concurrent.CountDownLatch cleaned = new java.util.concurrent.CountDownLatch(1);
    private volatile BridgeChannel channel;
    private volatile Thread reader;

    SandboxSession(String sessionId, ScratchStorage scratch, RuntimeCommands runtime, SandboxLauncher launcher, RunnerConfig config) {
        this(sessionId, scratch, runtime, launcher, config, Clock.systemUTC());
    }

    SandboxSession(
        String sessionId, ScratchStorage scratch, RuntimeCommands runtime, SandboxLauncher launcher, RunnerConfig config, Clock clock
    ) {
        this.clock = clock;
        this.sessionId = sessionId;
        this.scratch = scratch;
        this.runtime = runtime;
        this.launcher = launcher;
        this.config = config;
        this.protocol = new BridgeProtocol(config.maxLineBytes());
    }

    String sessionId() {
        return sessionId;
    }

    /** Creates the session's volume; refused when it already has one. */
    void prepareVolume() {
        scratch.create(sessionId);
    }

    /** Starts the container and returns once it has said {@code ready} and is running the pinned image. */
    void startContainer() {
        if (dead.get()) {
            throw new WorkbenchException(STOPPED);
        }
        try {
            channel = launcher.start(SandboxSpec.runArgs(config, sessionId, scratch.mountSpec(sessionId)), config.maxLineBytes());
        } catch (IOException e) {
            kill("start failed");
            throw new WorkbenchException("The analysis sandbox could not be started.", e);
        }
        if (dead.get()) {
            // A kill ran while the container was being created. It had nothing to remove, and it cannot run twice, so this does it.
            removeContainer();
            throw new WorkbenchException(STOPPED);
        }
        reader = Thread.ofVirtual().name("sbx-reader-" + sessionId).start(this::readLoop);
        BridgeEvent first = next(config.readyTimeout());
        if (first == null) {
            kill("no ready in time");
            throw new WorkbenchException("The analysis sandbox did not start in time.");
        }
        if (!(first instanceof BridgeEvent.Ready ready) || ready.kernel() != null) {
            kill("output before ready");
            throw new WorkbenchException("The analysis sandbox did not start correctly.");
        }
        verifyImage();
    }

    /** Stops the bridge and removes the container, whatever state they are in. Never throws. */
    private void removeContainer() {
        BridgeChannel current = channel;
        if (current != null) {
            current.destroy(); // first: closing stdin can wait behind a write the frozen bridge never reads
            current.closeInput();
        }
        String name = SandboxSpec.containerName(sessionId);
        bestEffort(List.of("kill", name));
        bestEffort(List.of("rm", "--force", name));
    }

    private boolean deleteVolume() {
        try {
            scratch.delete(sessionId);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True once the container has been started, whether or not it is still alive. */
    boolean isStarted() {
        return channel != null;
    }

    boolean isDead() {
        return dead.get();
    }

    boolean containerRunning() {
        BridgeChannel current = channel;
        return current != null && !dead.get() && current.isAlive();
    }

    void send(String line) {
        BridgeChannel current = channel;
        if (current == null || dead.get()) {
            throw new WorkbenchException(STOPPED);
        }
        try {
            current.send(line);
        } catch (IOException e) {
            kill("write failed");
            throw new WorkbenchException(STOPPED, e);
        }
    }

    /**
     * @return the next checked event, or null if none arrives within {@code max}
     * @throws WorkbenchException once the session is dead (killed here or by the reader on a bad or missing line)
     */
    BridgeEvent next(Duration max) {
        Object event;
        try {
            event = events.poll(max.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill("interrupted");
            throw new WorkbenchException(STOPPED, e);
        }
        if (dead.get() || event == DEAD) {
            throw new WorkbenchException(STOPPED);
        }
        return (BridgeEvent) event;
    }

    /** Ends the session now: kills and removes the container, deletes the volume. Idempotent; never throws. */
    void kill(String reason) {
        if (!dead.compareAndSet(false, true)) {
            if (Thread.currentThread() != reader) { // the reader is what the first kill interrupts: it must not wait on it
                try {
                    cleaned.await(2, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return;
        }
        boolean interrupted = Thread.interrupted(); // an interrupted caller is when cleanup matters most, and it would abort at once
        try {
            LOG.info("Sandbox session {} ended: {}", sessionId, reason);
            removeContainer();
            if (!deleteVolume()) {
                // A container the runtime was still creating appears after it was removed, and holds the volume until it is removed again.
                removeContainer();
                if (!deleteVolume()) {
                    LOG.warn("Sandbox session {}: the scratch volume could not be deleted; the start-up sweep will retry", sessionId);
                }
            }
            Thread thread = reader;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
            }
            events.clear();
            events.offer(DEAD);
        } finally {
            cleaned.countDown();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Runs a cell in the conversation's kernel, which the bridge starts on first use. If that makes more kernels than {@code cap}, the
     * least recently used one is shut down first (its conversation gets a fresh kernel, and loses its variables, the next time it runs
     * code).
     *
     * @param conversationId names the kernel, so it is checked here against what the bridge accepts
     */
    CellRun runInKernel(String conversationId, String cell, String code, Duration timeout, int cap) {
        requireKernelId(conversationId);
        String evicted = kernels.touch(conversationId, cap, clock.instant());
        if (evicted != null) {
            send(BridgeProtocol.shutdown(evicted));
        }
        CellRun run = runCell(conversationId, cell, code, timeout);
        if (run.kernelEnded()) {
            kernels.remove(conversationId);
        }
        return run;
    }

    boolean hasKernel(String conversationId) {
        return kernels.has(conversationId);
    }

    /** Shuts the kernel down and forgets it: the next cell for it starts fresh. A no-op for a kernel the session does not hold. */
    void dropKernel(String conversationId) {
        if (kernels.has(conversationId)) {
            send(BridgeProtocol.shutdown(conversationId));
            kernels.remove(conversationId);
        }
    }

    /**
     * Restarts the kernel in place and waits for its {@code ready}: variables are gone, the session folder and other kernels are not. A
     * no-op for a kernel the session does not hold. A restart that is never confirmed ends the session.
     */
    void restartKernel(String conversationId) {
        if (!kernels.has(conversationId)) {
            return;
        }
        send(BridgeProtocol.restart(conversationId));
        long deadline = System.nanoTime() + config.restartTimeout().toNanos();
        while (true) {
            BridgeEvent event = next(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
            if (event == null) {
                kill("no ready after a restart");
                throw new WorkbenchException("The analysis sandbox did not restart the kernel in time.");
            }
            if (event instanceof BridgeEvent.Ready ready && conversationId.equals(ready.kernel())) {
                kernels.touch(conversationId, Integer.MAX_VALUE, clock.instant());
                return;
            }
        }
    }

    /** @return the kernels not used since {@code cutoff}, for the idle expiry */
    List<String> idleKernels(java.time.Instant cutoff) {
        return kernels.idleSince(cutoff);
    }

    /** Whether the bridge would accept the id as a kernel name; a caller checks this before any call that fails the whole session. */
    static boolean isValidKernelId(String id) {
        return id != null && KERNEL_ID.matcher(id).matches();
    }

    private static void requireKernelId(String id) {
        if (!isValidKernelId(id)) {
            throw new WorkbenchException("The conversation id cannot name a kernel.");
        }
    }

    /**
     * Runs one cell and returns when the bridge says it is done. The runner, not the bridge, makes sure it ends: after {@code timeout} the
     * kernel is sent {@code interrupt}; if the cell is still running after the grace period, {@code shutdown} for that kernel (which kills
     * its process, and which model code cannot ignore); and if the bridge does not confirm that either, the container is killed.
     *
     * @param cell an id unique across the session, so an event's cell id says which cell it belongs to
     * @throws WorkbenchException when the sandbox dies or has to be killed; the session is gone then, volume included
     */
    CellRun runCell(String kernel, String cell, String code, Duration timeout) {
        send(BridgeProtocol.exec(kernel, cell, code));
        List<SandboxMessage> messages = new java.util.ArrayList<>();
        long kept = 0;
        long dropped = 0;
        boolean sawError = false;
        int errorsKept = 0;
        long deadline = System.nanoTime() + timeout.toNanos();
        int stage = 0; // 0 running, 1 interrupted, 2 kernel shut down
        boolean overdue = false; // output keeps arriving past the deadline, so the poll never comes back empty
        while (true) {
            BridgeEvent event = overdue ? null : next(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
            overdue = false;
            if (event == null) {
                stage++;
                if (stage == 1) {
                    send(BridgeProtocol.interrupt(kernel, cell));
                } else if (stage == 2) {
                    send(BridgeProtocol.shutdown(kernel));
                } else {
                    kill("a cell did not stop");
                    throw new WorkbenchException(
                        "The analysis sandbox had to be shut down because a cell would not stop. The loaded data was removed: load the cohort again."
                    );
                }
                deadline = System.nanoTime() + config.killGrace().toNanos();
                continue;
            }
            if (event instanceof BridgeEvent.Done done && done.cell().equals(cell)) {
                CellOutcome outcome = stage > 0 ? CellOutcome.TIMED_OUT
                    : "ok".equals(done.status()) && !sawError ? CellOutcome.SUCCEEDED : CellOutcome.ERRORED;
                if (dropped > 0) {
                    messages.add(new SandboxMessage.Stream("stderr", "[output truncated: " + dropped + " bytes dropped]"));
                }
                return new CellRun(messages, outcome, stage == 2);
            }
            overdue = System.nanoTime() >= deadline;
            if (event instanceof BridgeEvent.Output output && output.cell().equals(cell)) {
                SandboxMessage message = output.message();
                if (message instanceof SandboxMessage.Error) {
                    sawError = true;
                    if (errorsKept < MAX_ERRORS_KEPT) {
                        errorsKept++;
                        messages.add(message);
                    } else {
                        dropped += sizeOf(message);
                    }
                    continue;
                }
                long size = sizeOf(message);
                if (kept + size <= config.maxOutputBytes()) {
                    kept += size;
                    messages.add(message);
                } else {
                    dropped += size;
                }
            }
        }
    }

    private static long sizeOf(SandboxMessage message) {
        return switch (message) {
            case SandboxMessage.Stream s -> MESSAGE_OVERHEAD + s.text().length();
            case SandboxMessage.Result r -> MESSAGE_OVERHEAD
                + (r.body().isTextual() ? r.body().asText().length() : r.body().toString().length())
                + (r.description() == null ? 0 : r.description().toString().length());
            case SandboxMessage.Error e -> MESSAGE_OVERHEAD + e.evalue().length() + e.traceback().stream().mapToLong(String::length).sum();
            case SandboxMessage.Unknown u -> MESSAGE_OVERHEAD + u.type().length();
        };
    }

    /** Asks the bridge to stop, gives it a moment, then kills. */
    void close() {
        BridgeChannel current = channel;
        Thread thread = reader;
        if (current != null && !dead.get()) {
            // On its own thread: a write the bridge never reads would hold this one, and the kill below must still come.
            Thread graceful = Thread.ofVirtual().start(() -> {
                try {
                    current.send(BridgeProtocol.shutdown(null));
                } catch (IOException ignored) {
                    // The kill below does the work.
                }
                current.closeInput();
            });
            try {
                graceful.join(config.killGrace());
                if (thread != null) {
                    thread.join(config.killGrace());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        kill("closed");
    }

    private void readLoop() {
        try {
            String line;
            while ((line = channel.readLine()) != null) {
                events.put(protocol.parse(line));
            }
            kill("the sandbox's output ended");
        } catch (ProtocolViolation e) {
            kill("protocol violation");
        } catch (LineTooLongException e) {
            kill("line over the size limit");
        } catch (IOException e) {
            kill("read failed");
        } catch (RuntimeException e) {
            kill("reader failed"); // fail closed: a dead reader would leave the session looking alive
        } catch (InterruptedException e) {
            // Killed while waiting for the caller to take an event: the kill already ran.
        }
    }

    private void verifyImage() {
        String expected = config.image();
        try {
            if (!IMAGE_ID.matcher(expected).matches()) {
                expected = command(List.of("image", "inspect", "--format", "{{.Id}}", expected));
            }
            String actual = command(List.of("inspect", "--format", "{{.Image}}", SandboxSpec.containerName(sessionId)));
            if (!sameImage(expected, actual)) {
                kill("wrong image");
                throw new WorkbenchException("The analysis sandbox is not running the expected image.");
            }
            String built = architecture(command(List.of("image", "inspect", "--format", "{{.Architecture}}", config.image())));
            String host = architecture(System.getProperty("os.arch"));
            if (built != null && host != null && !built.equals(host)) { // emulated, it starts and says ready, then no kernel runs
                kill("wrong platform");
                throw new WorkbenchException(
                    "The analysis sandbox image is built for " + built + " but this host is " + host
                        + ". Rebuild the image for this host (SBX_PLATFORM)."
                );
            }
        } catch (IOException e) {
            kill("image check failed");
            throw new WorkbenchException("The analysis sandbox could not be checked.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill("interrupted");
            throw new WorkbenchException(STOPPED, e);
        }
    }

    /** @return {@code amd64} or {@code arm64} for the names runtimes and JVMs use for them, else null (not compared) */
    private static String architecture(String name) {
        return switch (name == null ? "" : name.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "amd64", "x86_64", "x64" -> "amd64";
            case "arm64", "aarch64" -> "arm64";
            default -> null;
        };
    }

    private String command(List<String> args) throws IOException, InterruptedException {
        RuntimeCommands.Result result = runtime.run(args, null);
        if (result.exitCode() != 0) {
            throw new IOException("The container runtime command failed.");
        }
        return result.stdout().strip();
    }

    private static boolean sameImage(String a, String b) {
        String x = a.replaceFirst("^sha256:", "");
        String y = b.replaceFirst("^sha256:", "");
        return !x.isEmpty() && !y.isEmpty() && (x.startsWith(y) || y.startsWith(x));
    }

    private void bestEffort(List<String> args) {
        try {
            runtime.run(args, null);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Sandbox session {}: a container runtime command failed during cleanup", sessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
