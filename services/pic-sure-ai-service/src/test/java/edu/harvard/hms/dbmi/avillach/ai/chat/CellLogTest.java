package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CellLogTest {

    private static final OutputHashes HASHES = new OutputHashes("s", "f");

    private static LoggedCell cell(String id, CellOutcome outcome, String... replaces) {
        return new LoggedCell(id, "code " + id, outcome, List.of(replaces), false, HASHES, null);
    }

    private static List<String> keptIds(CellLog log) {
        return log.kept().stream().map(LoggedCell::cellId).toList();
    }

    @Test
    void keptSkipsFailedDroppedAndReplaced() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.ERRORED));
        log.append(cell("c2", CellOutcome.SUCCEEDED, "c1"));
        log.append(cell("c3", CellOutcome.SUCCEEDED));
        log.append(cell("c4", CellOutcome.TIMED_OUT));
        log.drop("c3");

        assertEquals(List.of("c2"), keptIds(log));
    }

    @Test
    void keptStaysInRunOrder() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.append(cell("c3", CellOutcome.SUCCEEDED));

        assertEquals(List.of("c1", "c2", "c3"), keptIds(log));
    }

    @Test
    void changeOfReportsReplacedByAndDropped() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.ERRORED));
        log.append(cell("c2", CellOutcome.SUCCEEDED, "c1"));
        log.append(cell("c3", CellOutcome.SUCCEEDED));
        log.drop("c3");
        log.append(cell("c4", CellOutcome.SUCCEEDED));

        assertEquals(Optional.of(new CellChange("replaced", "c2")), log.changeOf("c1"));
        assertEquals(Optional.of(new CellChange("dropped", null)), log.changeOf("c3"));
        assertEquals(Optional.empty(), log.changeOf("c4"));
        assertEquals(Optional.empty(), log.changeOf("c2"));
    }

    @Test
    void aFailedCellNothingReplacedHasNoChange() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.ERRORED));

        assertEquals(Optional.empty(), log.changeOf("c1"));
    }

    @Test
    void droppingAnUnknownCellChangesNothing() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        long before = log.version();

        assertFalse(log.drop("nope"));
        assertEquals(before, log.version());
    }

    @Test
    void rollingBackRestoresCellsDropsAndFiles() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.noteFile("a.csv");
        CellLog.Checkpoint checkpoint = log.checkpoint();

        log.append(cell("c2", CellOutcome.SUCCEEDED, "c1"));
        log.drop("c1");
        log.noteFile("b.csv");
        log.saveLayout(List.of(new NotebookItem.CellRef("c2")));
        log.rollBackTo(checkpoint);

        assertEquals(List.of("c1"), keptIds(log));
        assertEquals(Optional.empty(), log.changeOf("c1"));
        assertEquals(List.of("a.csv"), log.files());
        assertEquals(Optional.empty(), log.layout());
    }

    @Test
    void aReplayVerdictIsStaleAfterAnyChange() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.recordReplay(true);
        assertTrue(log.reproduced());

        log.append(cell("c2", CellOutcome.SUCCEEDED));

        assertFalse(log.reproduced());
    }

    @Test
    void aFailedReplayIsNotReproduced() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.recordReplay(false);

        assertFalse(log.reproduced());
    }

    @Test
    void aRollbackDoesNotMakeAStaleVerdictFresh() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        CellLog.Checkpoint checkpoint = log.checkpoint();
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.recordReplay(true);

        log.rollBackTo(checkpoint);

        assertFalse(log.reproduced());
    }

    @Test
    void filesAreListedOnceInTheOrderNoted() {
        CellLog log = new CellLog();
        log.noteFile("a.csv");
        log.noteFile("b.csv");
        log.noteFile("a.csv");

        assertEquals(List.of("a.csv", "b.csv"), log.files());
    }

    @Test
    void concurrentAppendsKeepEveryCell() throws Exception {
        CellLog log = new CellLog();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        for (int t = 0; t < 2; t++) {
            int thread = t;
            pool.submit(() -> {
                start.await();
                for (int i = 0; i < 200; i++) {
                    log.append(cell("t" + thread + "-" + i, CellOutcome.SUCCEEDED));
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(400, log.kept().size());
    }

    // ---- the layout the download uses, and what a replay verdict can vouch for ----

    private static List<String> refIds(List<NotebookItem> layout) {
        return layout.stream().filter(item -> item instanceof NotebookItem.CellRef).map(item -> ((NotebookItem.CellRef) item).cellId())
            .toList();
    }

    @Test
    void theEffectiveLayoutIsEveryKeptCellWhenNothingWasSaved() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.ERRORED));
        log.append(cell("c3", CellOutcome.SUCCEEDED));

        assertEquals(List.of("c1", "c3"), refIds(log.effectiveLayout()));
        assertEquals(List.of("c1", "c3"), log.effectiveCellIds());
    }

    @Test
    void theEffectiveLayoutIsTheSavedOneWhileEveryCellItNamesIsStillKept() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        List<NotebookItem> saved = List.of(new NotebookItem.Markdown("About"), new NotebookItem.CellRef("c2"));
        log.saveLayout(saved);

        assertEquals(saved, log.effectiveLayout());
        assertEquals(List.of("c2"), log.effectiveCellIds());
    }

    @Test
    void aSavedLayoutIsAbandonedOnceACellItNamesIsDroppedOrReplaced() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.saveLayout(List.of(new NotebookItem.CellRef("c2")));
        log.drop("c2");

        assertEquals(List.of("c1"), log.effectiveCellIds());

        CellLog replaced = new CellLog();
        replaced.append(cell("c1", CellOutcome.SUCCEEDED));
        replaced.saveLayout(List.of(new NotebookItem.CellRef("c1")));
        replaced.append(cell("c2", CellOutcome.SUCCEEDED, "c1"));

        assertEquals(List.of("c2"), replaced.effectiveCellIds());
    }

    @Test
    void clearingTheLayoutReturnsToEveryKeptCell() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.saveLayout(List.of(new NotebookItem.CellRef("c2")));

        log.clearLayout();

        assertEquals(Optional.empty(), log.layout());
        assertEquals(List.of("c1", "c2"), log.effectiveCellIds());
    }

    @Test
    void aReplayOfOtherCellsThanTheDownloadHoldsVouchesForNothing() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.saveLayout(List.of(new NotebookItem.CellRef("c1")));

        log.recordReplay(true, List.of("c1", "c2"));
        assertFalse(log.reproduced(), "every kept cell was replayed, but the download holds only c1");

        log.recordReplay(true, List.of("c1"));
        assertTrue(log.reproduced());
    }

    @Test
    void theReplayedCellsMustBeInTheOrderTheDownloadRunsThem() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.saveLayout(List.of(new NotebookItem.CellRef("c2"), new NotebookItem.CellRef("c1")));

        log.recordReplay(true, List.of("c1", "c2"));

        assertFalse(log.reproduced());
    }

    private static ReportDraft report(String... cellIds) {
        List<ReportDraft.Item> items =
            java.util.Arrays.stream(cellIds).<ReportDraft.Item>map(id -> new ReportDraft.Cell(id, null)).toList();
        return new ReportDraft("t", Map.of(ReportDraft.Section.RESULTS, items), false, false);
    }

    @Test
    void aReportIsReadyOnlyWhenDoneAndEveryCellIsKept() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.append(cell("c2", CellOutcome.SUCCEEDED));
        log.saveReport(report("c1", "c2"));
        assertTrue(log.readyReport().isEmpty(), "not finished");

        log.saveReport(report("c1", "c2").finished(true));
        assertTrue(log.readyReport().isPresent());
        log.append(cell("c3", CellOutcome.SUCCEEDED));
        assertTrue(log.readyReport().isPresent(), "a new cell does not matter to it");

        CellLog.Checkpoint before = log.checkpoint();
        log.drop("c2");
        assertTrue(log.readyReport().isEmpty());
        log.rollBackTo(before);
        log.append(cell("c4", CellOutcome.SUCCEEDED, "c1"));
        assertTrue(log.readyReport().isEmpty());
    }

    @Test
    void changingAReportUndoesItsFinishAndItsCheck() {
        ReportDraft changed =
            report("c1").finished(true).with("new", Map.of(ReportDraft.Section.METHODS, List.of(new ReportDraft.Cell("c0", null))));

        assertFalse(changed.done());
        assertFalse(changed.reproduced());
        assertEquals(List.of("c0", "c1"), changed.cellIds(), "in a paper's order, not the order written");
    }

    @Test
    void savingAReportLeavesTheNotebookVerdictAlone() {
        CellLog log = new CellLog();
        log.append(cell("c1", CellOutcome.SUCCEEDED));
        log.recordReplay(true);

        log.saveReport(report("c1").finished(false));

        assertTrue(log.reproduced());
    }

    @Test
    void rollingBackRestoresTheReportAndLoads() {
        CellLog log = new CellLog();
        LoadedData first = new LoadedData("cohort-1.csv", 3, List.of("age"), List.of());
        log.noteLoad(first);
        log.saveReport(report("c1"));
        CellLog.Checkpoint before = log.checkpoint();
        log.noteLoad(new LoadedData("cohort-2.csv", 3, List.of("age"), List.of()));
        log.saveReport(report("c2"));

        log.rollBackTo(before);

        assertEquals(List.of(first), log.loads());
        assertEquals(List.of("cohort-1.csv"), log.files());
        assertEquals(List.of("c1"), log.report().orElseThrow().cellIds());
    }
}
