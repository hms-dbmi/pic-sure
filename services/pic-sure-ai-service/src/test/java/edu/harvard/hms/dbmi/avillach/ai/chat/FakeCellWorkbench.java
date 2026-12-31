package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.DataSchema;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayCell;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReplayResult;

/**
 * The smallest workbench the cell-log tests need: cell ids c1, c2, ...; the outcome, hashes and view of each run are settable, and a replay
 * answers what the test queued (by default, a success with the hashes each cell was run with).
 */
final class FakeCellWorkbench implements AnalysisWorkbench {

    private static final ObjectMapper JSON = new ObjectMapper();

    final List<String> runs = new ArrayList<>();
    final Deque<CellOutcome> outcomes = new ArrayDeque<>();
    final Deque<OutputHashes> hashesToGive = new ArrayDeque<>();
    /** What each cell was run with, by its source, so a default replay can answer the same hashes. */
    final java.util.Map<String, OutputHashes> hashesBySource = new java.util.HashMap<>();
    OutputHashes hashes;
    RuntimeException failure;
    JsonNode view = JSON.createObjectNode().put("stdout", "ok");
    private int cells;

    /** The cells each replay was asked to run, in order. */
    final List<List<ReplayCell>> replays = new ArrayList<>();
    /** When set, the next replay answers this instead of matching the first run. */
    ReplayResult nextReplay;
    RuntimeException replayFailure;

    @Override
    public CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner) {
        if (failure != null) {
            throw failure;
        }
        runs.add(code);
        cells++;
        CellOutcome outcome = outcomes.isEmpty() ? CellOutcome.SUCCEEDED : outcomes.poll();
        OutputHashes given = hashesToGive.isEmpty() ? hashes : hashesToGive.poll();
        hashesBySource.put(code, given);
        return new CellResult("c" + cells, new ModelView(view), "view-" + cells, outcome, given);
    }

    @Override
    public ReplayResult replay(String owner, String conversationId, List<ReplayCell> cellsToRun, Duration timeout, int maxKernelsPerOwner) {
        replays.add(List.copyOf(cellsToRun));
        if (replayFailure != null) {
            throw replayFailure;
        }
        if (nextReplay != null) {
            ReplayResult answer = nextReplay;
            nextReplay = null;
            return answer;
        }
        return new ReplayResult(
            cellsToRun.stream().map(cell -> hashesBySource.get(cell.code())).toList(),
            cellsToRun.stream().map(cell -> CellOutcome.SUCCEEDED).toList()
        );
    }

    /** What renderPaperPage answers, and the pages it was asked for. */
    byte[] page;
    RuntimeException pageFailure;
    final List<Integer> pagesDrawn = new ArrayList<>();

    @Override
    public byte[] renderPaperPage(String owner, byte[] pdf, int number, edu.harvard.hms.dbmi.avillach.ai.workbench.PaperLimits limits) {
        if (pageFailure != null) {
            throw pageFailure;
        }
        pagesDrawn.add(number);
        return page;
    }

    @Override
    public List<String> loadData(String owner, String name, java.io.InputStream content) {
        throw new UnsupportedOperationException();
    }

    @Override
    public DataSchema schema(String owner) {
        return new DataSchema(List.of());
    }

    @Override
    public void close(String owner) {}

    @Override
    public void closeAll() {}

    @Override
    public void resetKernel(String owner, String conversationId) {}
}
