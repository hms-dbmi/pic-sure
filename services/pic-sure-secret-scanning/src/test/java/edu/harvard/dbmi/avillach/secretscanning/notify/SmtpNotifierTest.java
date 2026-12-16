package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessagePreparator;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SmtpNotifierTest {

    private static final String FROM = "secret-scanning@example.org";

    private final JavaMailSender sender = mock(JavaMailSender.class);
    private final SmtpNotifier notifier = new SmtpNotifier(sender, FROM);

    @Test
    void anAlertIsOneMessageToEveryRecipient() throws Exception {
        notifier.send(
            notification(
                List.of("security@example.org", "ops@example.org"), "Leaked token revoked — Test Deployment", "Body\n", Audience.ALERT
            )
        );

        MimeMessage message = sent();
        assertThat(message.getFrom()).containsExactly(new InternetAddress(FROM));
        assertThat(message.getRecipients(RecipientType.TO))
            .containsExactly(new InternetAddress("security@example.org"), new InternetAddress("ops@example.org"));
        assertThat(message.getSubject()).isEqualTo("Leaked token revoked — Test Deployment");
        assertThat(message.getContent()).isEqualTo("Body\n");
        assertThat(message.getContentType()).isEqualTo("text/plain; charset=UTF-8");
    }

    @Test
    void anOwnerMessageGoesToTheOwnerAlone() throws Exception {
        notifier.send(notification(List.of("owner@example.org"), "Your key was revoked", "Hello Zoë\n", Audience.OWNER));

        MimeMessage message = sent();
        assertThat(message.getFrom()).containsExactly(new InternetAddress(FROM));
        assertThat(message.getAllRecipients()).containsExactly(new InternetAddress("owner@example.org"));
        assertThat(message.getSubject()).isEqualTo("Your key was revoked");
        assertThat(message.getContent()).isEqualTo("Hello Zoë\n");
    }

    @Test
    void anAlertWithNoRecipientsSendsNothing() {
        notifier.send(notification(List.of(), "Subject", "Body", Audience.ALERT));

        verifyNoInteractions(sender);
    }

    @Test
    void aSendFailurePropagates() {
        var failure = new MailSendException("connection refused");
        doThrow(failure).when(sender).send(any(MimeMessagePreparator.class));

        assertThatThrownBy(() -> notifier.send(notification(List.of("security@example.org"), "Subject", "Body", Audience.ALERT)))
            .isSameAs(failure);
    }

    @Test
    @Timeout(30)
    void atMostFourMessagesAreSentAtOnce() throws InterruptedException {
        var inside = new AtomicInteger();
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            inside.incrementAndGet();
            release.await();
            return null;
        }).when(sender).send(any(MimeMessagePreparator.class));

        var threads = new ArrayList<Thread>();
        for (int i = 0; i <= SmtpNotifier.MAX_CONCURRENT_SENDS; i++) {
            threads.add(
                Thread.ofPlatform().start(() -> notifier.send(notification(List.of("security@example.org"), "S", "B", Audience.ALERT)))
            );
        }
        try {
            await().atMost(20, TimeUnit.SECONDS)
                .until(() -> threads.stream().allMatch(thread -> thread.getState() == Thread.State.WAITING));
            assertThat(inside.get()).isEqualTo(SmtpNotifier.MAX_CONCURRENT_SENDS);
        } finally {
            release.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
        }
        assertThat(inside.get()).isEqualTo(SmtpNotifier.MAX_CONCURRENT_SENDS + 1);
    }

    private MimeMessage sent() throws Exception {
        var preparator = ArgumentCaptor.forClass(MimeMessagePreparator.class);
        verify(sender).send(preparator.capture());
        var message = new MimeMessage((Session) null);
        preparator.getValue().prepare(message);
        message.saveChanges();
        return message;
    }

    private static Notification notification(List<String> recipients, String subject, String body, Audience audience) {
        return new Notification(recipients, subject, body, audience, Action.REVOKED, "test-token-display", "0".repeat(64));
    }
}
