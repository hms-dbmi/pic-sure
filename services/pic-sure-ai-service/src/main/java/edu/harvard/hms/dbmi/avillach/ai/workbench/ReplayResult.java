package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * What a replay found: for each cell it ran, in order, how it ended and the hashes of its output. The output itself is discarded. A replay
 * stops at the first cell that does not succeed, so these lists can be shorter than the cells it was given.
 *
 * @param hashes the output hashes of each cell run
 * @param outcomes how each cell run ended
 */
public record ReplayResult(List<OutputHashes> hashes, List<CellOutcome> outcomes) {

    public ReplayResult {
        hashes = List.copyOf(hashes);
        outcomes = List.copyOf(outcomes);
    }
}
