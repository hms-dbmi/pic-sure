package edu.harvard.dbmi.avillach.secretscanning.web;

import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;

/** Takes the matches of a delivery whose signature checked out. */
public interface MatchHandler {

    /**
     * @param requestId the id that the delivery's log lines carry
     * @param arrivedAt when the delivery arrived, which is when the time GitHub allows for an answer started
     * @param matches the delivery's matches, one per distinct token, in the order GitHub sent them
     * @return the status GitHub gets for the delivery
     */
    HttpStatus handle(String requestId, Instant arrivedAt, List<Match> matches);
}
