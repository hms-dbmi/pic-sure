package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;

/**
 * The real {@link AnalysisWorkbench}: one sandbox container per owner ({@link SandboxSession}), one Python kernel per conversation inside
 * it, and the owner's cohort files on a scratch volume. The sandbox is untrusted: everything it sends is checked by {@link BridgeProtocol}
 * and the model sees only what {@link ModelViewGate} lets through. Whenever a session ends, however it ends, its container, its volume and
 * its views are gone.
 *
 * <p>One owner's calls run one at a time. Different owners run in parallel. {@link #close} and {@link #closeAll} do not wait for a running
 * cell: they end the session under it, and the cell's caller gets a {@link WorkbenchException}.
 */
public final class SandboxRunner implements AnalysisWorkbench, AutoCloseable {

    /** The kernel that reads the loaded file's columns. A conversation cannot use this id, so no conversation can share the kernel. */
    static final String SCHEMA_KERNEL = "_sbx_schema";

    /** As large as the models take an image without scaling it down themselves. */
    private static final int PAGE_LONGEST_SIDE_PX = 1_568;
    private static final Logger LOG = LoggerFactory.getLogger(SandboxRunner.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.util.concurrent.atomic.AtomicLong CELL_IDS = new java.util.concurrent.atomic.AtomicLong();
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_COLUMNS = 10_000;
    private static final int MAX_NAME_CHARS = 256;
    private static final String SCHEMA_CODE = """
        import json as _j, pandas as _p, time as _t
        _f = __FILE__
        _d = _p.read_csv(_f, nrows=1000)
        _m = set()
        with open(_f, 'rb') as _h:
            _tab = any(b'\\t' in _b for _b in iter(lambda: _h.read(1 << 20), b''))
        if _tab:
            _end = _t.monotonic() + 12
            for _c in _p.read_csv(_f, dtype=str, chunksize=20000):
                _m.update(c for c in _c.columns if c not in _m and _c[c].str.contains('\\t', regex=False).any())
                if _t.monotonic() > _end:
                    break
        print(_j.dumps([[str(c), str(t), c in _m] for c, t in _d.dtypes.items()]))
        """;
    private static final Duration SCHEMA_TIMEOUT = Duration.ofSeconds(30);
    private static final String DATA_GONE = "The analysis sandbox stopped and its data was removed. Load the cohort again.";

    private final ScratchStorage scratch;
    private final RuntimeCommands runtime;
    /** Runs the parse script: a shorter timeout than {@link #runtime}, and a cap on what it prints. */
    private final RuntimeCommands paperRuntime;
    private final SandboxLauncher launcher;
    private final RunnerConfig config;
    private final ModelViewGate gate;
    private final ViewSink views;
    private final Clock clock;
    private final WorkbenchAudit audit;
    private final ConcurrentMap<String, OwnerState> owners = new ConcurrentHashMap<>();
    private volatile SessionReaper reaper;

    public SandboxRunner(
        ScratchStorage scratch, RuntimeCommands runtime, SandboxLauncher launcher, RunnerConfig config, ModelViewGate gate, ViewSink views
    ) {
        this(scratch, runtime, launcher, config, gate, views, Clock.systemUTC());
    }

    public SandboxRunner(
        ScratchStorage scratch, RuntimeCommands runtime, RuntimeCommands paperRuntime, SandboxLauncher launcher, RunnerConfig config,
        ModelViewGate gate, ViewSink views, WorkbenchAudit audit
    ) {
        this(scratch, runtime, paperRuntime, launcher, config, gate, views, Clock.systemUTC(), audit);
    }

    SandboxRunner(
        ScratchStorage scratch, RuntimeCommands runtime, SandboxLauncher launcher, RunnerConfig config, ModelViewGate gate, ViewSink views,
        Clock clock
    ) {
        this(scratch, runtime, runtime, launcher, config, gate, views, clock, WorkbenchAudit.none());
    }

    SandboxRunner(
        ScratchStorage scratch, RuntimeCommands runtime, RuntimeCommands paperRuntime, SandboxLauncher launcher, RunnerConfig config,
        ModelViewGate gate, ViewSink views, Clock clock, WorkbenchAudit audit
    ) {
        this.audit = audit;
        this.scratch = scratch;
        this.runtime = runtime;
        this.paperRuntime = paperRuntime;
        this.launcher = launcher;
        this.config = config;
        this.gate = gate;
        this.views = views;
        this.clock = clock;
    }

    /** What the runner knows about one owner. Fields other than the volatile ones are guarded by {@link #lock}. */
    private static final class OwnerState {
        final String sessionId = "o" + HexFormat.of().formatHex(randomBytes(12));
        final ReentrantLock lock = new ReentrantLock();
        volatile SandboxSession session;
        volatile boolean closed;
        /** Set with its audit event once there is a session, so only a session that was opened is recorded as closed. */
        volatile boolean opened;
        volatile CloseReason closeReason = CloseReason.FAILED;
        final AtomicBoolean closeRecorded = new AtomicBoolean();
        volatile Instant lastUsed;
        /** The file run_code and describe_data use: the one loaded or chosen last. */
        String dataFile;
        String patientIdColumn;
        /** Every file loaded in this session, with its header; they stay in the volume until the session ends. */
        final Map<String, LoadedFile> loaded = new HashMap<>();
        DataSchema schema;
        int cells;

        OwnerState(Instant now) {
            this.lastUsed = now;
        }

        /**
         * Unique across every session of this runner, so a cell log keyed by the id never sees one twice, even after a session restarts.
         */
        String nextCell() {
            cells++;
            return "c" + CELL_IDS.incrementAndGet();
        }

        private static byte[] randomBytes(int n) {
            byte[] bytes = new byte[n];
            RANDOM.nextBytes(bytes);
            return bytes;
        }
    }

    @Override
    public List<String> loadData(String owner, String name, InputStream content) {
        BufferedInputStream in = null;
        List<String> header;
        try {
            if (content == null) {
                throw new WorkbenchException("There is no content to load.");
            }
            if (!ScratchStorage.isValidFileName(name)) {
                closeQuietly(content);
                throw new WorkbenchException("The file name is not valid.");
            }
            in = new BufferedInputStream(content, 8192);
            header = readHeader(in);
            gate.view(List.of(), CellOutcome.SUCCEEDED, header.getFirst()); // refuses a first column that cannot name the patient id
        } catch (WorkbenchException e) {
            closeQuietly(content);
            throw e;
        } catch (IllegalArgumentException e) {
            closeQuietly(content);
            throw new WorkbenchException("The first column's name cannot be used as the patient id.");
        }
        OwnerState state = usableState(owner);
        try {
            boolean created;
            try {
                created = createSession(owner, state);
            } catch (RuntimeException e) {
                closeQuietly(in);
                throw e;
            }
            // A file this session has loaded is never replaced, and a failed copy never has its final name, so a failure here leaves the
            // session's earlier data as it was: dataFile below only moves once the file is in place. A name it has not loaded may be on
            // disk
            // from a publish that failed ambiguously after the move; the caller's bytes are the same query's, so they take its place.
            try {
                if (state.loaded.containsKey(name)) {
                    scratch.writeNew(state.sessionId, name, in);
                } else {
                    scratch.write(state.sessionId, name, in);
                }
            } catch (RuntimeException | Error e) {
                if (created) {
                    discard(owner, state); // nothing was ever loaded: do not leave an empty session and its volume behind
                }
                throw e;
            }
            state.loaded.put(name, new LoadedFile(header, -1));
            state.dataFile = name;
            state.patientIdColumn = header.getFirst();
            state.schema = null;
            state.lastUsed = clock.instant();
            return header;
        } finally {
            state.lock.unlock();
        }
    }

    /** The owner's state, locked, with no session yet or one that is alive. The caller unlocks. */
    private OwnerState usableState(String owner) {
        while (true) {
            OwnerState state = lockedState(owner, true);
            SandboxSession existing = state.session;
            if (existing == null || !existing.isDead()) {
                return state;
            }
            discard(owner, state); // its bridge died after the last call: the data went with it, so start over
            state.lock.unlock();
        }
    }

    /** Creates the session and its volume when the owner has none; true if it did. The container starts later. */
    private boolean createSession(String owner, OwnerState state) {
        if (state.session != null) {
            return false;
        }
        SandboxSession session = new SandboxSession(state.sessionId, scratch, runtime, launcher, config, clock);
        try {
            session.prepareVolume();
        } catch (RuntimeException e) {
            state.closed = true; // a call waiting on this state's lock must not carry on with it
            owners.remove(owner, state);
            throw e;
        }
        state.session = session;
        audit.sessionOpened(owner, state.sessionId);
        state.opened = true;
        if (state.closed) { // closed while the volume was being made
            session.kill("closed");
            recordClose(owner, state, state.closeReason);
            throw new WorkbenchException("The analysis session was closed.");
        }
        return true;
    }

    @Override
    public PaperText readPaper(String owner, byte[] pdf, PaperLimits limits) {
        return PaperText.fromScript(
            runPaperScript(
                owner, pdf, "parse_pdf.py",
                List.of(
                    Integer.toString(limits.maxPages()), Integer.toString(limits.maxTextChars()), Integer.toString(limits.minTextChars()),
                    Long.toString(limits.parseTimeout().toSeconds())
                ), "The paper could not be read."
            ), limits
        );
    }

    @Override
    public byte[] renderPaperPage(String owner, byte[] pdf, int page, PaperLimits limits) {
        int maxBytes = config.gateLimits().maxImageBytes();
        return PaperPage.fromScript(
            runPaperScript(
                owner, pdf, "render_page.py",
                List.of(
                    Integer.toString(page), Integer.toString(PAGE_LONGEST_SIDE_PX), Long.toString(limits.parseTimeout().toSeconds()),
                    Integer.toString(maxBytes)
                ), "This page of the paper could not be drawn."
            ), maxBytes
        );
    }

    /**
     * Runs one of the image's paper scripts, with the PDF on its stdin. It is a process of its own in the container, not a cell, so it is
     * not run through {@link #guarded}: when it fails, the session and any cohort in it are as they were.
     *
     * @return what it printed
     */
    private String runPaperScript(String owner, byte[] pdf, String script, List<String> scriptArgs, String failure) {
        OwnerState state = usableState(owner);
        try {
            createSession(owner, state);
            ensureRunning(owner, state);
            List<String> args = new ArrayList<>(
                List.of("exec", "-i", SandboxSpec.containerName(state.sessionId), "/opt/venv/bin/python", "-I", "/opt/sandbox/" + script)
            );
            args.addAll(scriptArgs);
            RuntimeCommands.Result result = paperRuntime.run(args, new ByteArrayInputStream(pdf));
            state.lastUsed = clock.instant();
            if (state.closed) {
                throw new WorkbenchException("The analysis session was closed.");
            }
            if (result.exitCode() != 0) {
                LOG.warn("Sandbox session {}: {} exited with {}", state.sessionId, script, result.exitCode());
                throw new WorkbenchException(failure);
            }
            return result.stdout();
        } catch (IOException e) {
            LOG.warn("Sandbox session {}: {} could not be run: {}", state.sessionId, script, e.getMessage());
            throw new WorkbenchException(failure, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkbenchException("Reading the paper was interrupted.", e);
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner) {
        if (SCHEMA_KERNEL.equals(conversationId)) {
            throw new WorkbenchException("That conversation id is reserved.");
        }
        if (!SandboxSession.isValidKernelId(conversationId)) { // refused here: inside guarded() it would end the owner's whole session
            throw new WorkbenchException("The conversation id cannot name a kernel.");
        }
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            throw new WorkbenchException("Load a cohort first.");
        }
        try {
            if (state.dataFile == null) {
                throw new WorkbenchException("Load a cohort first.");
            }
            SandboxSession session = ensureRunning(owner, state);
            String cell = state.nextCell();
            CellRun run = runAudited(
                owner, state, cell, code, false, () -> session.runInKernel(conversationId, cell, code, timeout, maxKernelsPerOwner)
            );
            ModelView model = gate.view(run.messages(), run.outcome(), state.patientIdColumn);
            if (state.closed) {
                throw new WorkbenchException("The analysis session was closed.");
            }
            String viewRef =
                run.messages().isEmpty() ? null : views.put(owner, state.sessionId, new UiView(run.messages(), state.patientIdColumn));
            if (state.closed) { // the session ended while the view was being stored: nothing may be left of it
                dropViews(owner, state);
                throw new WorkbenchException("The analysis session was closed.");
            }
            state.lastUsed = clock.instant();
            return new CellResult(cell, model, viewRef, run.outcome(), OutputHashes.of(run.messages()));
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public ReplayResult replay(String owner, String conversationId, List<ReplayCell> cells, Duration timeout, int maxKernelsPerOwner) {
        requireConversation(conversationId);
        if (cells.isEmpty()) {
            return new ReplayResult(List.of(), List.of());
        }
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            throw new WorkbenchException("Load a cohort first.");
        }
        try {
            if (state.dataFile == null) { // a session that has only read a paper
                throw new WorkbenchException("Load a cohort first.");
            }
            SandboxSession session = ensureRunning(owner, state);
            // A kernel that has to be restarted, a folder that cannot be cleared: either leaves the replay unable to prove anything, so
            // the session goes and its data with it, as for any other failure of the workbench.
            guarded(owner, state, () -> {
                session.restartKernel(conversationId);
                scratch.clearExcept(state.sessionId, java.util.Set.copyOf(state.loaded.keySet()));
                return null;
            });
            List<OutputHashes> hashes = new ArrayList<>();
            List<CellOutcome> outcomes = new ArrayList<>();
            for (ReplayCell cell : cells) {
                String id = state.nextCell();
                CellRun run = runAudited(
                    owner, state, id, cell.code(), true,
                    () -> session.runInKernel(conversationId, id, cell.code(), timeout, maxKernelsPerOwner)
                );
                hashes.add(OutputHashes.of(run.messages()));
                outcomes.add(run.outcome());
                if (run.outcome() != CellOutcome.SUCCEEDED) {
                    break;
                }
            }
            if (state.closed) {
                throw new WorkbenchException("The analysis session was closed.");
            }
            state.lastUsed = clock.instant();
            return new ReplayResult(hashes, outcomes);
        } finally {
            state.lock.unlock();
        }
    }

    /** Refuses a conversation id the bridge would refuse, before it can reach a call that ends the whole session. */
    private static void requireConversation(String conversationId) {
        if (SCHEMA_KERNEL.equals(conversationId) || !SandboxSession.isValidKernelId(conversationId)) {
            throw new WorkbenchException(
                SCHEMA_KERNEL.equals(conversationId) ? "That conversation id is reserved." : "The conversation id cannot name a kernel."
            );
        }
    }

    @Override
    public Optional<LoadedFile> useData(String owner, String name) {
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            return Optional.empty();
        }
        try {
            LoadedFile file = state.loaded.get(name);
            SandboxSession session = state.session;
            if (file == null || session == null || session.isDead()) {
                return Optional.empty();
            }
            state.dataFile = name;
            state.patientIdColumn = file.columns().getFirst();
            state.schema = null;
            state.lastUsed = clock.instant();
            return Optional.of(file);
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public void setRowCount(String owner, String name, long rows) {
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            return;
        }
        try {
            LoadedFile file = state.loaded.get(name);
            if (file != null) {
                state.loaded.put(name, new LoadedFile(file.columns(), rows));
            }
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public DataSchema schema(String owner) {
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            throw new WorkbenchException("No data is loaded yet.");
        }
        try {
            if (state.dataFile == null) {
                throw new WorkbenchException("No data is loaded yet.");
            }
            if (state.schema != null) {
                return state.schema;
            }
            SandboxSession session = ensureRunning(owner, state);
            String cell = state.nextCell();
            String file = state.dataFile;
            CellRun run = guarded(owner, state, () -> session.runCell(SCHEMA_KERNEL, cell, schemaCode(file), SCHEMA_TIMEOUT));
            state.schema = parseSchema(run);
            state.lastUsed = clock.instant();
            return state.schema;
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public void close(String owner) {
        close(owner, CloseReason.REQUESTED);
    }

    @Override
    public Optional<String> sessionId(String owner) {
        OwnerState state = owners.get(owner);
        return state == null || !state.opened || state.closed ? Optional.empty() : Optional.of(state.sessionId);
    }

    @Override
    public void close(String owner, CloseReason reason) {
        OwnerState state = owners.remove(owner);
        if (state != null) {
            end(owner, state, reason);
        }
    }

    /** Ends a session already removed from the map: its sandbox, volume and views go. Never throws. */
    private void end(String owner, OwnerState state, CloseReason reason) {
        state.closeReason = reason; // before closed: a call still opening the session reads it once it sees closed
        state.closed = true;
        recordClose(owner, state, reason);
        try {
            SandboxSession session = state.session;
            if (session != null) {
                session.close();
            }
        } catch (RuntimeException e) {
            LOG.warn("Closing the analysis session {} failed", state.sessionId);
        } finally {
            dropViews(owner, state);
        }
    }

    @Override
    public void resetKernel(String owner, String conversationId) {
        if (SCHEMA_KERNEL.equals(conversationId)) {
            return;
        }
        OwnerState state = lockedState(owner, false);
        if (state == null) {
            return;
        }
        try {
            SandboxSession session = state.session;
            if (session == null || !session.isStarted() || session.isDead()) {
                return;
            }
            try {
                session.dropKernel(conversationId);
            } catch (WorkbenchException e) {
                discard(owner, state);
            }
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public void closeAll() {
        for (String owner : List.copyOf(owners.keySet())) {
            try {
                close(owner, CloseReason.SHUTDOWN);
            } catch (RuntimeException e) {
                LOG.warn("Closing an analysis session failed");
            }
        }
    }

    /** Stops the background reaper and ends every session. */
    @Override
    public void close() {
        SessionReaper current = reaper;
        if (current != null) {
            current.close();
        }
        closeAll();
    }

    /**
     * Starts the background work: a sweep of leftovers once (if asked), then the idle expiry on a fixed delay. A runner that is not started
     * this way never expires anything by itself.
     */
    public void startBackground(Duration every, boolean sweepOnStart) {
        reaper = SessionReaper.start(sweepOnStart ? this::sweep : () -> {
        }, this::expireIdle, every);
    }

    boolean reaperRunning() {
        SessionReaper current = reaper;
        return current != null && current.running();
    }

    /**
     * Closes every session not used for the idle timeout, and shuts down a kernel nobody has used for it (its conversation gets a fresh one
     * the next time it runs code). A session with a call in progress is in use and is skipped.
     */
    void expireIdle() {
        Instant cutoff = clock.instant().minus(config.idleTimeout());
        for (var entry : List.copyOf(owners.entrySet())) {
            String owner = entry.getKey();
            OwnerState state = entry.getValue();
            try {
                if (!state.lock.tryLock()) {
                    continue;
                }
                try {
                    if (state.closed) {
                        continue;
                    }
                    if (state.lastUsed.isBefore(cutoff)) {
                        if (owners.remove(owner, state)) {
                            end(owner, state, CloseReason.IDLE);
                        }
                        continue;
                    }
                    SandboxSession session = state.session;
                    if (session != null && session.isStarted() && !session.isDead()) {
                        try {
                            for (String kernel : session.idleKernels(cutoff)) {
                                session.dropKernel(kernel);
                            }
                        } catch (WorkbenchException e) {
                            discard(owner, state);
                        }
                    }
                } finally {
                    state.lock.unlock();
                }
            } catch (RuntimeException e) {
                LOG.warn("Expiring an idle analysis session failed");
            }
        }
    }

    /**
     * Removes what a crashed or restarted service left behind: sandbox containers and scratch volumes no live session owns. Scratch helper
     * containers are removed too, but only when no session is live, since one may be a live session's write in progress. The containers go
     * first, because a runtime will not delete a volume a container still mounts. A runtime that cannot be asked is logged, not thrown.
     */
    void sweep() {
        sweep(id -> true, true);
    }

    /**
     * Like {@link #sweep()}, for the leftovers whose session id passes {@code ours}, and no scratch helpers: for a caller that shares the
     * runtime with other services' sandboxes (the real-runtime checks) and must not touch theirs.
     */
    void sweepOnly(java.util.function.Predicate<String> ours) {
        sweep(ours, false);
    }

    private void sweep(java.util.function.Predicate<String> ours, boolean includeHelpers) {
        java.util.Set<String> live = new java.util.HashSet<>();
        owners.values().forEach(state -> live.add(state.sessionId));
        try {
            RuntimeCommands.Result listed = runtime.run(List.of("ps", "-a", "--filter", "name=sbx-", "--format", "{{.Names}}"), null);
            if (listed.exitCode() == 0) {
                for (String name : listed.stdout().lines().map(String::strip).toList()) {
                    String id = name.startsWith(SandboxSpec.NAME_PREFIX) ? name.substring(SandboxSpec.NAME_PREFIX.length()) : null;
                    boolean stray = id != null && !live.contains(id) && ours.test(id);
                    boolean helper = includeHelpers && name.startsWith("sbx-helper-") && live.isEmpty();
                    if (stray || helper) {
                        runtime.run(List.of("rm", "--force", name), null);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("The sweep could not list or remove leftover sandboxes");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            for (String id : scratch.sessionIds()) {
                if (!live.contains(id) && ours.test(id)) {
                    scratch.delete(id);
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("The sweep could not list or remove leftover scratch volumes");
        }
    }

    /** The owner's state, locked, or null if there is none (or, when not creating, none that is open). The caller unlocks. */
    private OwnerState lockedState(String owner, boolean create) {
        while (true) {
            OwnerState state = create ? owners.computeIfAbsent(owner, o -> new OwnerState(clock.instant())) : owners.get(owner);
            if (state == null) {
                return null;
            }
            state.lock.lock();
            if (!state.closed) {
                return state;
            }
            state.lock.unlock();
            if (!create) {
                return null;
            }
        }
    }

    private SandboxSession ensureRunning(String owner, OwnerState state) {
        SandboxSession session = state.session;
        if (session.isDead()) {
            discard(owner, state);
            throw new WorkbenchException(DATA_GONE);
        }
        if (!session.isStarted()) {
            guarded(owner, state, () -> {
                session.startContainer();
                return null;
            });
        }
        return session;
    }

    /** Runs a session operation; if the workbench fails, the session is gone, so nothing of it is kept. */
    private <T> T guarded(String owner, OwnerState state, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (WorkbenchException e) {
            discard(owner, state);
            throw e;
        }
    }

    /** Records the end of a session that was opened, once: a close can race the failure it causes in a running cell. */
    private void recordClose(String owner, OwnerState state, CloseReason reason) {
        if (state.opened && state.closeRecorded.compareAndSet(false, true)) {
            audit.sessionClosed(owner, state.sessionId, reason.name().toLowerCase(Locale.ROOT));
        }
    }

    /** Runs a researcher's cell as {@link #guarded} does, and records it however it ends. */
    private CellRun runAudited(String owner, OwnerState state, String cell, String code, boolean replay, Supplier<CellRun> operation) {
        long started = System.nanoTime();
        CellRun run = null;
        try {
            run = guarded(owner, state, operation);
            return run;
        } finally {
            audit.cellRan(
                owner, state.sessionId, cell, run == null ? "failed" : run.outcome().name().toLowerCase(Locale.ROOT),
                run == null ? null : exceptionType(run), code, Duration.ofNanos(System.nanoTime() - started),
                run == null ? 0 : outputBytes(run), replay
            );
        }
    }

    private static String exceptionType(CellRun run) {
        return run.messages().stream().filter(SandboxMessage.Error.class::isInstance).map(SandboxMessage.Error.class::cast)
            .map(SandboxMessage.Error::ename).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** The size of what the cell printed, showed and raised. */
    private static long outputBytes(CellRun run) {
        long bytes = 0;
        for (SandboxMessage message : run.messages()) {
            bytes += switch (message) {
                case SandboxMessage.Stream stream -> utf8Length(stream.text());
                case SandboxMessage.Result result -> result.body() == null ? 0 : utf8Length(result.body().toString());
                case SandboxMessage.Error error -> error.traceback().stream().mapToLong(SandboxRunner::utf8Length).sum();
                case SandboxMessage.Unknown unknown -> 0;
            };
        }
        return bytes;
    }

    private static long utf8Length(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    private void discard(String owner, OwnerState state) {
        state.closed = true;
        recordClose(owner, state, CloseReason.FAILED);
        owners.remove(owner, state);
        SandboxSession session = state.session;
        if (session != null) {
            session.kill("discarded");
        }
        dropViews(owner, state);
    }

    private void dropViews(String owner, OwnerState state) {
        try {
            views.dropAll(owner, state.sessionId);
        } catch (RuntimeException e) {
            LOG.warn("Dropping an analysis session's views failed");
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Closing is only to release the source.
            }
        }
    }

    /** Reads the first line without consuming it: the stream is rewound so the whole file, header included, is written. */
    private static List<String> readHeader(BufferedInputStream in) {
        try {
            in.mark(MAX_HEADER_BYTES + 1);
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            boolean any = false;
            while ((b = in.read()) != -1) {
                any = true;
                if (b == '\n') {
                    break;
                }
                if (line.size() >= MAX_HEADER_BYTES) {
                    throw new WorkbenchException("The file's header line is too long.");
                }
                line.write(b);
            }
            if (!any) {
                throw new WorkbenchException("The file is empty.");
            }
            in.reset();
            return parseHeader(line.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new WorkbenchException("The file could not be read.", e);
        }
    }

    /** Splits a CSV header line, honouring double quotes. A name must be present, readable and not absurdly long. */
    static List<String> parseHeader(String raw) {
        String line = raw.startsWith("﻿") ? raw.substring(1) : raw;
        if (line.endsWith("\r")) {
            line = line.substring(0, line.length() - 1);
        }
        List<String> names = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                names.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new WorkbenchException("The file's header has an unclosed quote.");
        }
        names.add(current.toString());
        if (names.size() > MAX_COLUMNS) {
            throw new WorkbenchException("The file has too many columns.");
        }
        for (String name : names) {
            if (name.isBlank() || name.length() > MAX_NAME_CHARS || name.chars().anyMatch(Character::isISOControl)) {
                throw new WorkbenchException("The file's header has a missing or unusable column name.");
            }
        }
        return List.copyOf(names);
    }

    /**
     * A fixed cell: the loaded file's name is checked against {@link ScratchStorage#isValidFileName}, so it holds nothing but safe
     * characters. Types come from the first rows, but a cell with several values can be anywhere, so the whole file is read for those: only
     * when it holds a tab at all, and for a limited time, so a very large file still gets its columns listed.
     */
    static String schemaCode(String file) {
        return SCHEMA_CODE.replace("__FILE__", TextNode.valueOf(file).toString());
    }

    private static DataSchema parseSchema(CellRun run) {
        String failure = "The data's columns could not be read.";
        if (run.outcome() != CellOutcome.SUCCEEDED) {
            throw new WorkbenchException(failure);
        }
        StringBuilder out = new StringBuilder();
        for (SandboxMessage message : run.messages()) {
            if (message instanceof SandboxMessage.Stream stream && stream.stream().equals("stdout")) {
                out.append(stream.text());
            }
        }
        String last = out.toString().lines().filter(l -> !l.isBlank()).reduce((a, b) -> b).orElse("");
        try {
            JsonNode pairs = JSON.readTree(last);
            if (pairs == null || !pairs.isArray() || pairs.size() > MAX_COLUMNS) {
                throw new WorkbenchException(failure);
            }
            List<DataSchema.Column> columns = new ArrayList<>();
            for (JsonNode pair : pairs) {
                if (
                    !pair.isArray() || pair.size() != 3 || !pair.get(0).isTextual() || !pair.get(1).isTextual() || !pair.get(2).isBoolean()
                        || pair.get(0).asText().length() > MAX_NAME_CHARS || pair.get(1).asText().length() > MAX_NAME_CHARS
                ) {
                    throw new WorkbenchException(failure);
                }
                columns.add(new DataSchema.Column(pair.get(0).asText(), pair.get(1).asText(), pair.get(2).booleanValue()));
            }
            return new DataSchema(columns);
        } catch (IOException e) {
            throw new WorkbenchException(failure);
        }
    }
}
