package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxRunnerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = SandboxSessionTest.IMAGE;
    private static final String CSV = "patient_id,age,sex\n1,40,F\n2,50,M\n";
    private static final Duration CELL = Duration.ofMillis(150);

    FakeContainerRuntime runtime;
    FakeBridge bridge;
    InMemoryViewSink views;
    SandboxRunner runner;
    FakeKernels kernels;
    /** Each message the runner sent the bridge, with how many scratch clears had run by then: it proves the order of a replay. */
    final java.util.List<String> bridgeLog = new java.util.concurrent.CopyOnWriteArrayList<>();

    private long clears() {
        return runtime.commands.stream().filter(command -> command.contains(ScratchStorage.CLEAR_SCRIPT)).count();
    }

    @BeforeEach
    void setUp() {
        runtime = new FakeContainerRuntime(IMAGE);
        bridge = new FakeBridge(runtime);
        views = new InMemoryViewSink(50);
        RunnerConfig config = RunnerConfig.defaults(IMAGE, "10001:10001")
            .withTimeouts(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofMinutes(30));
        runner = new SandboxRunner(
            new ScratchStorage(runtime, IMAGE, "10001:10001"), runtime, bridge, config, new ModelViewGate(ModelViewGate.Limits.defaults()),
            views
        );
        kernels = new FakeKernels();
        kernels.install();
    }

    /**
     * A pretend sandbox. Cells: {@code ok}, {@code x=N}, {@code show x}, {@code boom}, {@code table}, {@code head}, {@code loop} (ends on
     * interrupt), {@code loop-ignore} (ends only when its kernel is shut down), {@code hang} (never ends), or the schema cell.
     */
    final class FakeKernels {
        final Map<String, Map<String, String>> vars = new HashMap<>();
        final Map<String, String[]> running = new HashMap<>();

        void install() {
            bridge.onReceive = this::handle;
        }

        private void handle(String line) {
            try {
                JsonNode n = JSON.readTree(line);
                String kernel = n.path("kernel").asText(null);
                bridgeLog.add(n.get("type").asText() + "@clears=" + clears());
                switch (n.get("type").asText()) {
                    case "exec" -> exec(kernel, n.get("cell").asText(), n.get("code").asText().strip());
                    case "interrupt" -> {
                        String[] cell = running.get(kernel);
                        if (cell != null && cell[1].equals("loop")) {
                            running.remove(kernel);
                            say(
                                "{\"type\":\"error\",\"cell\":\"" + cell[0]
                                    + "\",\"ename\":\"KeyboardInterrupt\",\"evalue\":\"\",\"traceback\":[]}"
                            );
                            say("{\"type\":\"done\",\"cell\":\"" + cell[0] + "\",\"status\":\"error\"}");
                        }
                    }
                    case "shutdown" -> {
                        if (kernel != null) {
                            vars.remove(kernel);
                            String[] cell = running.remove(kernel);
                            if (cell != null && !cell[1].equals("hang")) {
                                say("{\"type\":\"done\",\"cell\":\"" + cell[0] + "\",\"status\":\"error\"}");
                            }
                        }
                    }
                    case "restart" -> {
                        vars.remove(kernel);
                        say("{\"type\":\"ready\",\"kernel\":\"" + kernel + "\"}");
                    }
                    default -> {
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private void exec(String kernel, String cell, String code) {
            Map<String, String> mine = vars.computeIfAbsent(kernel, k -> new HashMap<>());
            if (code.startsWith("import json")) {
                say(stream(cell, "[[\"patient_id\",\"int64\",false],[\"age\",\"int64\",false],[\"sex\",\"object\",true]]\n"));
            } else if (code.startsWith("x=")) {
                mine.put("x", code.substring(2));
            } else if (code.equals("show x")) {
                say(stream(cell, mine.getOrDefault("x", "<undefined>")));
            } else if (code.equals("ok")) {
                say(stream(cell, "ok"));
            } else if (code.equals("head")) {
                say(stream(cell, new String(runtime.scratch.stdinSeen, StandardCharsets.UTF_8).lines().findFirst().orElse("")));
            } else if (code.equals("boom")) {
                say("{\"type\":\"error\",\"cell\":\"" + cell + "\",\"ename\":\"ValueError\",\"evalue\":\"bad\",\"traceback\":[]}");
                say("{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"error\"}");
                return;
            } else if (code.equals("table")) {
                say(
                    "{\"type\":\"result\",\"cell\":\"" + cell + "\",\"mime\":\"" + ModelViewGate.TABLE_MIME + "\",\"body\":{\"columns\":"
                        + "[{\"name\":\"patient_id\",\"dtype\":\"int64\"}],\"rows\":[[1],[2]],\"totalRows\":2,\"truncated\":false}}"
                );
            } else if (code.startsWith("loop") || code.equals("hang")) {
                running.put(kernel, new String[] {cell, code});
                return;
            }
            say("{\"type\":\"done\",\"cell\":\"" + cell + "\",\"status\":\"ok\"}");
        }

        private void say(String line) {
            bridge.last().emit(line);
        }
    }

    private static String stream(String cell, String text) {
        return JSON.createObjectNode().put("type", "stream").put("cell", cell).put("stream", "stdout").put("text", text).toString();
    }

    private static InputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private List<String> load(String owner) {
        return runner.loadData(owner, "q1.csv", bytes(CSV));
    }

    private CellResult run(String owner, String conversation, String code) {
        return runner.run(owner, conversation, code, CELL, 2);
    }

    private String stdout(CellResult result) {
        return result.model().content().toString();
    }

    private void assertNothingLeft(String owner) {
        assertTrue(runtime.containers.isEmpty(), "no sandbox container");
        assertTrue(runtime.volumes().isEmpty(), "no scratch volume");
        assertEquals(0, views.count(owner), "no views");
    }

    @Test
    void runningBeforeAnyDataIsLoadedIsRefused() {
        WorkbenchException e = assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
        assertTrue(e.getMessage().contains("Load a cohort"));
        assertTrue(runtime.commands.isEmpty());
    }

    @Test
    void aRunResultCarriesHashesOfTheCellsMessages() {
        load("alice");

        CellResult first = run("alice", "conv", "ok");
        CellResult again = run("alice", "conv", "ok");
        CellResult failed = run("alice", "conv", "boom");

        assertNotNull(first.hashes());
        assertEquals(first.hashes(), again.hashes(), "the same output hashes the same");
        assertTrue(!first.hashes().strict().equals(failed.hashes().strict()), "a different output hashes differently");
    }

    @Test
    void aCellIdIsNeverReusedWhenTheSessionEndsAndANewOneStarts() {
        load("alice");
        String first = run("alice", "conv", "ok").cellId();
        runner.close("alice");
        load("alice");

        String second = run("alice", "conv", "ok").cellId();

        assertTrue(!first.equals(second), "a cell log keyed by cell id must not see the same id twice: " + first);
    }

    // ---- replay: restart the kernel, clear the scratch folder, run the kept cells again ----

    private ReplayResult replay(String owner, String conversation, String... codes) {
        List<ReplayCell> cells = new java.util.ArrayList<>();
        for (int i = 0; i < codes.length; i++) {
            cells.add(new ReplayCell("k" + i, codes[i]));
        }
        return runner.replay(owner, conversation, cells, CELL, 2);
    }

    @Test
    void replayRestartsTheKernelThenClearsTheScratchFolderThenRunsTheCellsInOrder() {
        load("alice");
        run("alice", "conv", "x=5");
        bridgeLog.clear();

        replay("alice", "conv", "ok", "show x");

        assertEquals(List.of("restart@clears=0", "exec@clears=1", "exec@clears=1"), bridgeLog);
    }

    @Test
    void replayClearsEverythingButTheLoadedCohortFiles() {
        load("alice");
        runner.loadData("alice", "q2.csv", bytes("patient_id,bmi\n1,22\n"));
        run("alice", "conv", "ok");

        replay("alice", "conv", "ok");

        List<String> clear =
            runtime.commands.stream().filter(command -> command.contains(ScratchStorage.CLEAR_SCRIPT)).findFirst().orElseThrow();
        // After the script come the shell's name, the folder, then the names to keep.
        int script = clear.indexOf(ScratchStorage.CLEAR_SCRIPT);
        assertEquals(ScratchStorage.SANDBOX_PATH, clear.get(script + 2));
        assertEquals(java.util.Set.of("q1.csv", "q2.csv"), java.util.Set.copyOf(clear.subList(script + 3, clear.size())));
    }

    @Test
    void replayStartsFromAFreshKernelSoEarlierVariablesAreGone() {
        load("alice");
        run("alice", "conv", "x=5");
        CellResult before = run("alice", "conv", "show x");

        ReplayResult replayed = replay("alice", "conv", "show x");

        assertTrue(!before.hashes().equals(replayed.hashes().getFirst()), "the replay saw no x");
    }

    @Test
    void replayHashesMatchARunOfTheSameCode() {
        load("alice");
        CellResult original = run("alice", "conv", "ok");

        ReplayResult replayed = replay("alice", "conv", "ok");

        assertEquals(List.of(original.hashes()), replayed.hashes());
        assertEquals(List.of(CellOutcome.SUCCEEDED), replayed.outcomes());
    }

    @Test
    void replayKeepsNoOutputAnywhere() {
        load("alice");
        run("alice", "conv", "ok");
        int viewsBefore = views.count("alice");

        replay("alice", "conv", "ok", "table", "ok");

        assertEquals(viewsBefore, views.count("alice"), "no view was stored for a replayed cell");
    }

    @Test
    void replayStopsAtTheFirstCellThatDoesNotSucceed() {
        load("alice");
        run("alice", "conv", "ok");

        ReplayResult replayed = replay("alice", "conv", "ok", "boom", "ok");

        assertEquals(List.of(CellOutcome.SUCCEEDED, CellOutcome.ERRORED), replayed.outcomes());
        assertEquals(2, replayed.hashes().size());
    }

    @Test
    void replayOfNoCellsTouchesNothing() {
        load("alice");
        run("alice", "conv", "ok");
        bridgeLog.clear();
        long commands = runtime.commands.size();

        ReplayResult replayed = replay("alice", "conv");

        assertTrue(replayed.hashes().isEmpty() && replayed.outcomes().isEmpty());
        assertTrue(bridgeLog.isEmpty());
        assertEquals(commands, runtime.commands.size());
    }

    @Test
    void replayLeavesOtherConversationsKernelsAlone() {
        load("alice");
        run("alice", "other", "x=7");
        run("alice", "conv", "x=5");

        replay("alice", "conv", "ok");

        assertTrue(stdout(run("alice", "other", "show x")).contains("7"), "the other conversation still has its variable");
    }

    @Test
    void replayWithNoDataLoadedIsRefusedAndTouchesNothing() {
        WorkbenchException e = assertThrows(WorkbenchException.class, () -> replay("alice", "conv", "ok"));

        assertTrue(e.getMessage().contains("Load a cohort"));
        assertTrue(runtime.commands.isEmpty());
    }

    @Test
    void replayRefusesAConversationIdTheBridgeWouldRefuseWithoutEndingTheSession() {
        load("alice");
        run("alice", "conv", "ok");

        for (String id : List.of("has space", "", SandboxRunner.SCHEMA_KERNEL)) {
            assertThrows(WorkbenchException.class, () -> replay("alice", id, "ok"), id);
        }

        assertEquals(1, runtime.volumes().size(), "the session and its data are still there");
        assertNotNull(run("alice", "conv", "ok"));
    }

    @Test
    void aReplayCellThatHangsEndsInAHardKillAndTheSessionAndItsVolumeAreGone() {
        load("alice");
        run("alice", "conv", "ok");

        assertThrows(WorkbenchException.class, () -> replay("alice", "conv", "ok", "hang"));

        assertNothingLeft("alice");
    }

    @Test
    void aFailedClearEndsTheSessionSoNoReplayRunsOnADirtyFolder() {
        load("alice");
        run("alice", "conv", "ok");
        runtime.scratch.runExit = 125;

        assertThrows(WorkbenchException.class, () -> replay("alice", "conv", "ok"));
        runtime.scratch.runExit = 0;

        assertTrue(
            bridgeLog.stream().noneMatch(line -> line.startsWith("exec") && line.endsWith("clears=0") && bridgeLog.indexOf(line) > 1)
        );
        assertNothingLeft("alice");
    }

    @Test
    void loadingCreatesTheVolumeAndStartsNoContainer() {
        assertEquals(List.of("patient_id", "age", "sex"), load("alice"));
        assertEquals(1, runtime.volumes().size());
        assertTrue(bridge.started.isEmpty());
    }

    @Test
    void theFirstHeaderColumnIsTheGatesPatientIdColumn() {
        load("alice");
        CellResult result = run("alice", "conv", "table");
        assertTrue(stdout(result).contains("patient-level data"), stdout(result));
    }

    @Test
    void aSecondLoadAfterTheSandboxIsRunningIsSeenWithoutARestart() {
        load("alice");
        run("alice", "conv", "ok");
        runner.loadData("alice", "q2.csv", bytes("patient_id,bmi\n1,22\n"));
        assertTrue(stdout(run("alice", "conv", "head")).contains("patient_id,bmi"));
        assertEquals(1, bridge.started.size());
        assertTrue(bridge.last().sent.stream().noneMatch(line -> line.contains("\"restart\"")));
    }

    @Test
    void aConversationIdTheBridgeWouldRefuseIsRefusedWithoutEndingTheSession() {
        load("alice");
        run("alice", "conv", "ok");
        for (String id : List.of("has space", "a/b", "x".repeat(129), "")) {
            assertThrows(WorkbenchException.class, () -> run("alice", id, "ok"), id);
        }
        assertEquals(1, runtime.volumes().size(), "the owner's session and data are still there");
        assertNotNull(run("alice", "conv", "ok"));
    }

    @Test
    void aFailedLoadLeavesTheEarlierDataUsable() {
        load("alice");
        String viewRef = run("alice", "conv", "ok").viewRef();
        runtime.scratch.runExit = 1;
        assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q2.csv", bytes("other\n1\n")));
        runtime.scratch.runExit = 0;
        assertNotNull(run("alice", "conv", "ok"), "the earlier cohort and the session are still there");
        assertTrue(views.get("alice", viewRef).isPresent());
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void useDataMakesAnEarlierFileActiveAgainAndKnowsNoOthers() {
        load("alice");
        runner.loadData("alice", "q2.csv", bytes("patient_id,bmi\n1,22\n"));
        runner.setRowCount("alice", "q1.csv", 7);
        assertEquals(-1, runner.useData("alice", "q2.csv").orElseThrow().rows(), "a count nobody set is unknown");
        assertEquals(new LoadedFile(List.of("patient_id", "age", "sex"), 7), runner.useData("alice", "q1.csv").orElseThrow());
        runner.schema("alice");
        assertTrue(
            bridge.last().sent.stream().anyMatch(line -> line.contains("_sbx_schema") && line.contains("q1.csv")),
            "the schema is read from the chosen file"
        );
        assertTrue(runner.useData("alice", "nope.csv").isEmpty());
        assertTrue(runner.useData("bob", "q1.csv").isEmpty());
        runner.close("alice");
        assertTrue(runner.useData("alice", "q1.csv").isEmpty(), "an ended session has no files");
    }

    @Test
    void aNameOnDiskThatTheSessionNeverLoadedIsTakenOverNotRefused() {
        load("alice");
        runtime.scratch.publishExit = ScratchStorage.EXISTS_EXIT; // a file is there, left by a publish that failed after the move

        assertEquals(List.of("other"), runner.loadData("alice", "q9.csv", bytes("other\n1\n")));

        runtime.scratch.publishExit = 0;
        assertEquals(List.of("other"), runner.useData("alice", "q9.csv").orElseThrow().columns());
    }

    @Test
    void aFailedFirstLoadLeavesNoEmptySessionBehind() {
        runtime.scratch.runExit = 1;
        assertThrows(WorkbenchException.class, () -> load("alice"));
        runtime.scratch.runExit = 0;

        assertNothingLeft("alice");
        assertEquals(List.of("patient_id", "age", "sex"), load("alice"), "a later load starts a fresh session");
    }

    @Test
    void setRowCountForAnUnknownOwnerOrFileChangesNothing() {
        runner.setRowCount("nobody", "q1.csv", 5);
        load("alice");
        runner.setRowCount("alice", "unknown.csv", 5);

        assertEquals(-1, runner.useData("alice", "q1.csv").orElseThrow().rows());
    }

    @Test
    void aNameAlreadyInTheSessionIsRefusedAndTheEarlierDataStaysActive() {
        load("alice");
        runtime.scratch.publishExit = ScratchStorage.EXISTS_EXIT;
        var thrown = assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q1.csv", bytes("other\n1\n")));
        runtime.scratch.publishExit = 0;
        assertTrue(thrown.getMessage().contains("already in the session"), thrown.getMessage());
        assertNotNull(run("alice", "conv", "ok"));
    }

    @Test
    void endingASessionNeverDropsTheViewsOfALaterOneOfTheSameOwner() {
        views.put("alice", "old", new UiView(List.of()));
        String kept = views.put("alice", "new", new UiView(List.of()));
        views.dropAll("alice", "old");
        assertEquals(1, views.count("alice"));
        assertTrue(views.get("alice", kept).isPresent());
        views.dropAll("alice", "new");
        assertEquals(0, views.count("alice"));
    }

    @Test
    void aHostileNameOrAnEmptyOrHeaderlessFileIsRefusedBeforeAnyRuntimeCall() {
        for (String name : List.of("../x.csv", "a b.csv", "", ".hidden", "x/y.csv")) {
            assertThrows(WorkbenchException.class, () -> runner.loadData("alice", name, bytes(CSV)), name);
        }
        assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q.csv", bytes("")));
        assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q.csv", bytes("\n1,2\n")));
        assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q.csv", bytes("\"unclosed,b\n1,2\n")));
        assertThrows(
            WorkbenchException.class, () -> runner.loadData("alice", "q.csv", bytes("_,b\n1,2\n")), "an id with no letter or digit"
        );
        assertThrows(WorkbenchException.class, () -> runner.loadData("alice", "q.csv", null));
        assertTrue(runtime.commands.isEmpty(), "nothing reached the runtime: " + runtime.commands);
    }

    @Test
    void aQuotedHeaderIsParsed() {
        assertEquals(
            List.of("patient id", "a,b", "c\"d"), runner.loadData("alice", "q.csv", bytes("\"patient id\",\"a,b\",\"c\"\"d\"\n1,2,3\n"))
        );
    }

    @Test
    void schemaReportsTheLoadedColumnsTheirTypesAndWhichHoldSeveralValues() {
        load("alice");
        DataSchema schema = runner.schema("alice");
        assertEquals(
            List.of(
                new DataSchema.Column("patient_id", "int64"), new DataSchema.Column("age", "int64"),
                new DataSchema.Column("sex", "object", true)
            ), schema.columns()
        );
        assertTrue(bridge.last().sent.stream().anyMatch(line -> line.contains("_sbx_schema") && line.contains("q1.csv")));
    }

    @Test
    void schemaWithoutDataIsAWorkbenchException() {
        assertThrows(WorkbenchException.class, () -> runner.schema("alice"));
        runner.loadData("bob", "q.csv", bytes(CSV));
        assertThrows(WorkbenchException.class, () -> runner.schema("alice"));
    }

    @Test
    void aCellErrorAndATimeoutAreResultsAndTheKernelIsUsableAfter() {
        load("alice");
        assertEquals(CellOutcome.ERRORED, run("alice", "conv", "boom").outcome());
        assertEquals(CellOutcome.TIMED_OUT, run("alice", "conv", "loop").outcome());
        CellResult after = run("alice", "conv", "ok");
        assertEquals(CellOutcome.SUCCEEDED, after.outcome());
        assertEquals(1, bridge.started.size());
    }

    @Test
    void aCellThatIgnoresTheInterruptIsEndedByShuttingItsKernelDownAndDataStays() {
        load("alice");
        assertEquals(CellOutcome.TIMED_OUT, run("alice", "conv", "loop-ignore").outcome());
        assertEquals(1, runtime.volumes().size());
        assertEquals(CellOutcome.SUCCEEDED, run("alice", "conv", "ok").outcome());
        assertEquals(1, bridge.started.size());
    }

    @Test
    void aDeadBridgeIsAWorkbenchExceptionAndTheSessionIsGone() throws Exception {
        load("alice");
        run("alice", "conv", "ok");
        bridge.last().eof();
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
        assertNothingLeft("alice");
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
    }

    @Test
    void loadingAfterTheBridgeDiedBetweenCellsStartsAFreshSession() throws Exception {
        load("alice");
        run("alice", "conv", "ok");
        bridge.last().eof();
        for (int i = 0; i < 100 && !runtime.volumes().isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertTrue(runtime.volumes().isEmpty(), "the dead session's volume is gone");
        assertEquals(List.of("patient_id", "age", "sex"), load("alice"));
        assertEquals(CellOutcome.SUCCEEDED, run("alice", "conv", "ok").outcome());
        assertEquals(2, bridge.started.size());
    }

    @Test
    void anUnavailableRuntimeIsAWorkbenchException() {
        load("alice");
        bridge.startFailure = new IOException("no docker");
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
        assertNothingLeft("alice");
    }

    @Test
    void twoConversationsShareTheDataAndNotTheirVariables() {
        load("alice");
        run("alice", "a", "x=5");
        assertTrue(stdout(run("alice", "b", "show x")).contains("<undefined>"));
        assertTrue(stdout(run("alice", "a", "show x")).contains("5"));
        assertEquals(1, bridge.started.size());
        assertEquals(1, runtime.volumes().size());
    }

    @Test
    void aRunPastTheKernelCapEvictsTheLeastRecentlyUsedAndItGetsAFreshKernel() {
        load("alice");
        runner.run("alice", "a", "x=5", CELL, 1);
        runner.run("alice", "b", "ok", CELL, 1);
        assertTrue(stdout(runner.run("alice", "a", "show x", CELL, 1)).contains("<undefined>"));
    }

    @Test
    void resetKernelClearsOneConversationsVariablesOnly() {
        load("alice");
        run("alice", "a", "x=5");
        run("alice", "b", "x=7");
        runner.resetKernel("alice", "a");
        assertTrue(stdout(run("alice", "a", "show x")).contains("<undefined>"));
        assertTrue(stdout(run("alice", "b", "show x")).contains("7"));
        assertEquals(1, runtime.volumes().size());
        assertDoesNotThrow(() -> runner.resetKernel("nobody", "a"));
        assertDoesNotThrow(() -> runner.resetKernel("alice", "never-ran"));
    }

    @Test
    void theSchemaKernelNameIsReserved() {
        load("alice");
        assertThrows(WorkbenchException.class, () -> run("alice", "_sbx_schema", "ok"));
        assertDoesNotThrow(() -> runner.resetKernel("alice", "_sbx_schema"));
    }

    @Test
    void everyCellsViewGoesToTheSinkAndTheResultCarriesOnlyTheReference() {
        load("alice");
        CellResult result = run("alice", "conv", "ok");
        assertNotNull(result.viewRef());
        assertEquals(List.of(new SandboxMessage.Stream("stdout", "ok")), views.get("alice", result.viewRef()).orElseThrow().messages());
        assertEquals(CellOutcome.SUCCEEDED, result.outcome());
        assertTrue(result.cellId().startsWith("c"));
    }

    @Test
    void closeFromABackgroundThreadForAnOwnerWithNoSessionDoesNotThrow() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> runner.close("nobody")).get();
        }
    }

    @Test
    void closeAndRunForTheSameOwnerAtTheSameTimeLeaveACleanlyClosedSession() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 25; i++) {
                load("alice");
                Future<Object> running = pool.submit(() -> {
                    try {
                        return run("alice", "conv", "ok");
                    } catch (WorkbenchException expected) {
                        return expected;
                    }
                });
                Future<?> closing = pool.submit(() -> runner.close("alice"));
                closing.get();
                running.get();
                runner.close("alice");
                assertNothingLeft("alice");
            }
        }
    }

    @Test
    void aCloseThatLandsBeforeTheContainerExistsStillLeavesNoContainerBehind() {
        load("alice");
        // The close runs in the gap between the start's "not dead" check and the container being created: it has no container to remove.
        bridge.beforeStart = () -> runner.close("alice");

        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));

        runner.close("alice");
        assertNothingLeft("alice");
    }

    @Test
    void closeDeletesTheSandboxTheFolderAndTheViews() {
        load("alice");
        run("alice", "conv", "ok");
        runner.close("alice");
        assertNothingLeft("alice");
        assertTrue(bridge.last().sent.contains(BridgeProtocol.shutdown(null)));
    }

    @Test
    void closeAllDoesTheSameForEveryOwnerAndNeverThrows() {
        assertDoesNotThrow(runner::closeAll);
        load("alice");
        load("bob");
        run("alice", "conv", "ok");
        runner.closeAll();
        assertNothingLeft("alice");
        assertEquals(0, views.count("bob"));
    }

    @Test
    void aTimeoutKillDeletesEverythingToo() {
        load("alice");
        run("alice", "conv", "ok");
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "hang"));
        assertNothingLeft("alice");
    }

    @Test
    void aSandboxThatNeverSaysReadyIsKilledAndEverythingGoes() {
        bridge.onStart = List.of();
        load("alice");
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
        assertNothingLeft("alice");
    }

    @Test
    void aWrongImageKillsTheSessionAndEverythingGoes() {
        runtime.reportedImageId = "sha256:" + "b".repeat(64);
        load("alice");
        assertThrows(WorkbenchException.class, () -> run("alice", "conv", "ok"));
        assertNothingLeft("alice");
    }

    @Test
    void owners_sessionsAreSeparate() {
        load("alice");
        load("bob");
        assertEquals(2, runtime.volumes().size());
        run("alice", "conv", "x=1");
        run("bob", "conv", "ok");
        runner.close("alice");
        assertEquals(1, runtime.volumes().size());
        assertEquals(CellOutcome.SUCCEEDED, run("bob", "conv", "ok").outcome());
    }
}
