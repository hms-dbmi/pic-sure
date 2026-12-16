package edu.harvard.dbmi.avillach.secretscanning.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Always on. Writes one line per notification with its audience, the action and the token's safe forms, and never the subject, body or
 * recipients, which can carry GitHub's URL and source or an address.
 */
@Component
public class LogNotifier implements Notifier {

    private static final Logger log = LoggerFactory.getLogger(LogNotifier.class);

    @Override
    public void send(Notification notification) {
        log.info(
            "Secret scanning notification to {}: action {}, token {}, sha256 {}, {} recipients", notification.audience(),
            notification.action(), notification.tokenDisplay(), notification.sha256(), notification.recipients().size()
        );
    }
}
