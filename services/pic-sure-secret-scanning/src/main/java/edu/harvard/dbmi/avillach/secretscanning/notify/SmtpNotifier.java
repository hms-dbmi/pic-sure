package edu.harvard.dbmi.avillach.secretscanning.notify;

import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;

/**
 * Emails each notification over SMTP as one plain-text UTF-8 message to all of its recipients, and sends nothing when it has none. A failed
 * send throws, so the dispatcher tries again. One delivery can carry many tokens and every notification is sent on a thread of its own, so
 * at most {@link #MAX_CONCURRENT_SENDS} messages are sent at once and the rest wait their turn.
 */
class SmtpNotifier implements Notifier {

    static final int MAX_CONCURRENT_SENDS = 4;

    private final Semaphore sends = new Semaphore(MAX_CONCURRENT_SENDS);
    private final JavaMailSender sender;
    private final String from;

    SmtpNotifier(JavaMailSender sender, String from) {
        this.sender = sender;
        this.from = from;
    }

    @Override
    public void send(Notification notification) {
        if (notification.recipients().isEmpty()) {
            return;
        }
        sends.acquireUninterruptibly();
        try {
            sender.send(message -> {
                var helper = new MimeMessageHelper(message, StandardCharsets.UTF_8.name());
                helper.setFrom(from);
                helper.setTo(notification.recipients().toArray(String[]::new));
                helper.setSubject(notification.subject());
                helper.setText(notification.body());
            });
        } finally {
            sends.release();
        }
    }
}
