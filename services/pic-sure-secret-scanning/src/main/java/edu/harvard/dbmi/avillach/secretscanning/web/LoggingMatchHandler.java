package edu.harvard.dbmi.avillach.secretscanning.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

/** Stands in until matches are processed: logs how many arrived, at debug level since the controller logs the delivery, and accepts it. */
@Component
class LoggingMatchHandler implements MatchHandler {

    private static final Logger log = LoggerFactory.getLogger(LoggingMatchHandler.class);

    @Override
    public HttpStatus handle(String requestId, List<Match> matches) {
        log.debug("Secret scanning request {}: {} matches received, not processed", requestId, matches.size());
        return HttpStatus.OK;
    }
}
