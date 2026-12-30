package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One conversation's append-only log of the cells the model ran. The download is built from this and nothing else: it holds code and how
 * each cell ended, never output. It changes only through the model's tool calls. A fix is a new cell that replaces the old one; the model
 * drops cells it does not want. The kept cells are those that succeeded and were neither dropped nor replaced.
 */
public final class CellLog {

    /** A copy of the log's state, to restore when a turn fails and is retried. */
    public static final class Checkpoint {
        private final List<LoggedCell> cells;
        private final List<String> files;
        private final List<NotebookItem> layout;
        private final Map<String, LoadedData> loads;
        private final ReportDraft report;

        private Checkpoint(
            List<LoggedCell> cells, List<String> files, List<NotebookItem> layout, Map<String, LoadedData> loads, ReportDraft report
        ) {
            this.cells = cells;
            this.files = files;
            this.layout = layout;
            this.loads = loads;
            this.report = report;
        }
    }

    private List<LoggedCell> cells = new ArrayList<>();
    private final LinkedHashSet<String> files = new LinkedHashSet<>();
    private List<NotebookItem> layout;
    private final LinkedHashMap<String, LoadedData> loads = new LinkedHashMap<>();
    /** Changing it leaves {@link #version} alone: the code downloads do not hold it, so their replay verdict still stands. */
    private ReportDraft report;
    private long version;
    private long replayedAt = -1;
    private boolean replayMatched;
    private List<String> replayedIds = List.of();

    /** Adds a cell to the end of the log. */
    public synchronized void append(LoggedCell cell) {
        cells.add(cell);
        version++;
    }

    /** @return the cell with this id, if the log holds it */
    public synchronized Optional<LoggedCell> find(String cellId) {
        return cells.stream().filter(cell -> cell.cellId().equals(cellId)).findFirst();
    }

    /**
     * Marks a cell dropped.
     *
     * @return false when the log holds no such cell, in which case nothing changes
     */
    public synchronized boolean drop(String cellId) {
        for (int i = 0; i < cells.size(); i++) {
            if (cells.get(i).cellId().equals(cellId)) {
                cells.set(i, cells.get(i).asDropped());
                version++;
                return true;
            }
        }
        return false;
    }

    /** @return the cells that succeeded and were neither dropped nor replaced, in run order */
    public synchronized List<LoggedCell> kept() {
        return cells.stream()
            .filter(cell -> cell.outcome() == edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome.SUCCEEDED && !cell.dropped())
            .filter(cell -> replacedBy(cell.cellId()).isEmpty()).toList();
    }

    /** @return how a later step changed the cell: dropped wins over replaced; empty for a cell nothing changed */
    public synchronized Optional<CellChange> changeOf(String cellId) {
        Optional<LoggedCell> cell = find(cellId);
        if (cell.isEmpty()) {
            return Optional.empty();
        }
        if (cell.get().dropped()) {
            return Optional.of(new CellChange("dropped", null));
        }
        return replacedBy(cellId).map(by -> new CellChange("replaced", by));
    }

    /** @return the id of the latest cell that lists this one in its replaces */
    private Optional<String> replacedBy(String cellId) {
        for (int i = cells.size() - 1; i >= 0; i--) {
            if (cells.get(i).replaces().contains(cellId)) {
                return Optional.of(cells.get(i).cellId());
            }
        }
        return Optional.empty();
    }

    /** Records a cohort file the session loaded, from the service's own records. A name already noted is not added twice. */
    public synchronized void noteFile(String name) {
        if (files.add(name)) {
            version++;
        }
    }

    /** @return the cohort files noted, in the order they were loaded */
    public synchronized List<String> files() {
        return List.copyOf(files);
    }

    /** Records a cohort file the session loaded, and what a report says about it. */
    synchronized void noteLoad(LoadedData load) {
        noteFile(load.file());
        loads.put(load.file(), load);
    }

    /** @return what was loaded, in the order it was first loaded */
    synchronized List<LoadedData> loads() {
        return List.copyOf(loads.values());
    }

    /** Keeps the draft report, in place of any earlier one. */
    synchronized void saveReport(ReportDraft draft) {
        report = draft;
    }

    /** @return the draft report as it was last saved, finished or not */
    synchronized Optional<ReportDraft> report() {
        return Optional.ofNullable(report);
    }

    /** @return the draft report when it is finished and every cell in it is still kept */
    synchronized Optional<ReportDraft> readyReport() {
        if (report == null || !report.done()) {
            return Optional.empty();
        }
        Set<String> keptIds = new HashSet<>();
        kept().forEach(cell -> keptIds.add(cell.cellId()));
        return keptIds.containsAll(report.cellIds()) ? Optional.of(report) : Optional.empty();
    }

    /** Saves the layout the model chose for the download. */
    public synchronized void saveLayout(List<NotebookItem> items) {
        layout = List.copyOf(items);
        version++;
    }

    /** @return the saved layout, if the model saved one since the last rollback */
    public synchronized Optional<List<NotebookItem>> layout() {
        return Optional.ofNullable(layout);
    }

    /** Forgets the saved layout, so the download is every kept cell again. */
    public synchronized void clearLayout() {
        if (layout != null) {
            layout = null;
            version++;
        }
    }

    /**
     * @return what the download holds: the saved layout while every cell it names is still kept, else every kept cell in run order. A drop
     *         or a replacement after the save sends it back to the default rather than leaving a cell out of the file silently
     */
    public synchronized List<NotebookItem> effectiveLayout() {
        List<LoggedCell> kept = kept();
        if (layout != null) {
            Set<String> keptIds = new HashSet<>();
            kept.forEach(cell -> keptIds.add(cell.cellId()));
            if (layout.stream().allMatch(item -> !(item instanceof NotebookItem.CellRef ref) || keptIds.contains(ref.cellId()))) {
                return layout;
            }
        }
        return NotebookItem.defaultLayout(kept);
    }

    /** @return the ids of the cells the download holds, in the order a reader runs them */
    public synchronized List<String> effectiveCellIds() {
        return effectiveLayout().stream().filter(item -> item instanceof NotebookItem.CellRef)
            .map(item -> ((NotebookItem.CellRef) item).cellId()).toList();
    }

    /** @return a number that rises on every change, so a verdict can tell whether the log moved since */
    public synchronized long version() {
        return version;
    }

    /** Records whether a replay of exactly the cells the download holds matched, against the log as it is now. */
    public synchronized void recordReplay(boolean matched) {
        recordReplay(matched, effectiveCellIds());
    }

    /**
     * Records whether a replay matched, and which cells it ran in which order.
     *
     * @param matched whether every cell's output matched its first run
     * @param cellIds the ids replayed, in order
     */
    public synchronized void recordReplay(boolean matched, List<String> cellIds) {
        replayedAt = version;
        replayMatched = matched;
        replayedIds = List.copyOf(cellIds);
    }

    /**
     * @return true only when a replay matched, ran exactly the cells the download holds in the order it holds them, and nothing changed
     *         since
     */
    public synchronized boolean reproduced() {
        return replayedAt == version && replayMatched && replayedIds.equals(effectiveCellIds());
    }

    /** @return a copy of the current state */
    public synchronized Checkpoint checkpoint() {
        return new Checkpoint(new ArrayList<>(cells), new ArrayList<>(files), layout, new LinkedHashMap<>(loads), report);
    }

    /** Restores an earlier state. The version still rises, so a replay verdict from before the rollback stays stale. */
    public synchronized void rollBackTo(Checkpoint checkpoint) {
        cells = new ArrayList<>(checkpoint.cells);
        files.clear();
        files.addAll(checkpoint.files);
        layout = checkpoint.layout;
        loads.clear();
        loads.putAll(checkpoint.loads);
        report = checkpoint.report;
        version++;
    }
}
