package edu.harvard.hms.dbmi.avillach.ai.workbench;

/**
 * One cell to run again in a replay.
 *
 * @param cellId the id the cell has in the caller's log, for the caller's own bookkeeping; the workbench does not use it
 * @param code the cell's source
 */
public record ReplayCell(String cellId, String code) {
}
