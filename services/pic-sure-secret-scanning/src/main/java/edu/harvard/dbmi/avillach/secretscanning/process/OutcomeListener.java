package edu.harvard.dbmi.avillach.secretscanning.process;

/**
 * Told about every {@link Outcome} as it is produced. Every bean of this type is called, on the thread that is processing the delivery and
 * before its next match is looked at, so an implementation must be safe to call from several deliveries at once and must hand slow work to
 * another thread. The call can come before or after GitHub has its answer. A listener that throws is logged and does not stop the other
 * listeners or the remaining matches.
 */
public interface OutcomeListener {

    /**
     * @param requestId the id that the delivery's log lines carry
     * @param outcome what was done about one of the delivery's tokens
     */
    void onOutcome(String requestId, Outcome outcome);
}
