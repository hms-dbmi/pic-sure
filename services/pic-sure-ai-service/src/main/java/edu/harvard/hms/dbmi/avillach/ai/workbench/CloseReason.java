package edu.harvard.hms.dbmi.avillach.ai.workbench;

/** Why an analysis session ended, for the audit log. */
public enum CloseReason {
    /** The researcher closed it. */
    REQUESTED,
    /** The last of the researcher's conversations was dropped. */
    CONVERSATIONS_DROPPED,
    /** Nobody used it for the idle timeout. */
    IDLE,
    /** The sandbox stopped or failed. */
    FAILED,
    /** The service shut down. */
    SHUTDOWN
}
