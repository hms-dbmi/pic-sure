package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.Set;

/**
 * One checked line from the sandbox bridge. Cell ids are assigned by the runner and unique across a session, so a cell id alone says which
 * kernel an event belongs to.
 */
public sealed interface BridgeEvent {

    /**
     * @param kernels the kernels running, sent once at start-up; empty for a per-kernel {@code ready}
     * @param kernel the kernel that restarted, for a per-kernel {@code ready}; null at start-up
     */
    record Ready(Set<String> kernels, String kernel) implements BridgeEvent {

        public Ready {
            kernels = Set.copyOf(kernels);
        }
    }

    /** A {@code stream}, {@code result} or {@code error} message for a cell. */
    record Output(String cell, SandboxMessage message) implements BridgeEvent {
    }

    /**
     * @param status {@code ok} or {@code error}, as the bridge claims
     */
    record Done(String cell, String status) implements BridgeEvent {
    }
}
