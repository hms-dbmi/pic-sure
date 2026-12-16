package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;

import java.util.List;

/**
 * One message about one leaked token, ready to send. The subject and body may carry GitHub's URL and source and the owner's details, so
 * {@link #toString()} prints only the fields that are safe to log.
 *
 * @param recipients the addresses to send it to; empty when the deployment has no alert recipients
 * @param subject the subject line
 * @param body the plain-text body
 * @param audience who it is for
 * @param action what was done about the token
 * @param tokenDisplay the token's display form, from the service and never PSAMA's
 * @param sha256 the token's SHA-256
 */
public record Notification(
    List<String> recipients, String subject, String body, Audience audience, Action action, String tokenDisplay, String sha256
) {

    public Notification {
        recipients = List.copyOf(recipients);
    }

    @Override
    public String toString() {
        return "Notification[audience=" + audience + ", action=" + action + ", token=" + tokenDisplay + ", sha256=" + sha256 + "]";
    }
}
