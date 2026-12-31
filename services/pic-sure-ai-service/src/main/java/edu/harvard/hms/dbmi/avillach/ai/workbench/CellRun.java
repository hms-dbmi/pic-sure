package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * What one cell did, before the gate has looked at it.
 *
 * @param messages the cell's messages in order, after the output budget
 * @param outcome how it ended
 * @param kernelEnded true when the cell had to be ended by shutting its kernel down, so the kernel and its variables are gone (the next
 *        cell for that conversation starts a fresh one)
 */
record CellRun(List<SandboxMessage> messages, CellOutcome outcome, boolean kernelEnded) {

    CellRun {
        messages = List.copyOf(messages);
    }
}
