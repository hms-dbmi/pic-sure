package edu.harvard.dbmi.avillach.secretscanning.process;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Logs one line per outcome: the action, our type name and the token's two safe forms, and nothing GitHub sent. */
@Component
class LoggingOutcomeListener implements OutcomeListener {

    private static final Logger log = LoggerFactory.getLogger(LoggingOutcomeListener.class);

    @Override
    public void onOutcome(String requestId, Outcome outcome) {
        log.info(
            "Secret scanning request {} outcome {}: type {}, token {}, sha256 {}", requestId, outcome.action(),
            outcome.typeName().orElse("none"), outcome.token().display(), outcome.token().sha256()
        );
    }
}
