package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Smtp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Creates the {@link SmtpNotifier} only when the SMTP host and sender are both set, so that a blank entry counts as no notifier for
 * {@code require-notifier}; a blank entry is reported with a warning while the beans are being defined, before any startup check can fail.
 * With SMTP on, startup fails when there are no alert recipients, because every alert would then go to nobody.
 */
@Configuration(proxyBeanMethods = false)
class SmtpNotifierConfiguration {

    private static final String PREFIX = "secret-scanning.notifiers.smtp";
    private static final Logger log = LoggerFactory.getLogger(SmtpNotifierConfiguration.class);

    @Bean
    @Conditional(Configured.class)
    SmtpNotifier smtpNotifier(SecretScanningProperties properties) {
        if (properties.alertRecipients().isEmpty()) {
            throw new IllegalStateException(
                "The SMTP notifier is configured, but secret-scanning.alert-recipients (ALERT_RECIPIENTS) is empty, so no alert would be sent"
            );
        }
        Smtp smtp = properties.notifiers().smtp();
        return new SmtpNotifier(mailSender(smtp), smtp.from());
    }

    /**
     * The mail session refuses to send unless the server upgrades the connection with STARTTLS and its certificate matches the host, and
     * gives up on a server that doesn't connect within 2 seconds or answer within 5, so a hung server can't hold a sending thread until
     * shutdown.
     */
    static JavaMailSenderImpl mailSender(Smtp smtp) {
        var sender = new JavaMailSenderImpl();
        sender.setHost(smtp.host());
        sender.setPort(smtp.port());
        boolean authenticate = smtp.username() != null && !smtp.username().isBlank();
        if (authenticate) {
            sender.setUsername(smtp.username());
            sender.setPassword(smtp.password());
        }
        var session = new Properties();
        session.setProperty("mail.smtp.auth", String.valueOf(authenticate));
        session.setProperty("mail.smtp.starttls.enable", "true");
        session.setProperty("mail.smtp.starttls.required", "true");
        session.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        session.setProperty("mail.smtp.connectiontimeout", "2000");
        session.setProperty("mail.smtp.timeout", "5000");
        session.setProperty("mail.smtp.writetimeout", "5000");
        sender.setJavaMailProperties(session);
        return sender;
    }

    private static List<String> missingSettings(Smtp smtp) {
        var missing = new ArrayList<String>();
        if (smtp.host() == null || smtp.host().isBlank()) {
            missing.add(PREFIX + ".host (SMTP_HOST)");
        }
        if (smtp.from() == null || smtp.from().isBlank()) {
            missing.add(PREFIX + ".from (SMTP_FROM)");
        }
        return missing;
    }

    /**
     * Matches when the SMTP host and sender are both set, and otherwise warns which are blank; {@code @ConditionalOnProperty} would count a
     * blank value as set.
     */
    static final class Configured implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            List<String> missing = Binder.get(context.getEnvironment()).bind(PREFIX, Smtp.class)
                .map(SmtpNotifierConfiguration::missingSettings).orElseGet(() -> missingSettings(new Smtp(null, 0, null, null, null)));
            if (!missing.isEmpty()) {
                log.warn("The SMTP notifier is off because these settings are blank: {}", String.join(", ", missing));
            }
            return missing.isEmpty();
        }
    }
}
