package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides who is told about an outcome and writes the messages from the templates under {@code notify/}. The alert recipients hear about
 * every token that was revoked, left working, unknown to PSAMA or not processed; nobody hears about one that was already inactive or isn't
 * ours. The owner hears only about a revoked token, and only when the type's {@code notify-owner} is on, PSAMA gave an email address, and,
 * for a JWT type, the owner's connection is in {@code owner-email.connections}. Every alert says whether the owner was told, and why not.
 */
@Component
public class NotificationPolicy {

    static final Set<String> ALERT_VALUES = Set.of(
        "deploymentName", "typeName", "displayPrefix", "displayPrefixSource", "sha256", "url", "source", "ownerName", "ownerEmail",
        "ownerConnection", "ownerTold", "runbookUrl"
    );
    static final Set<String> OWNER_VALUES = Set.of("deploymentName", "displayPrefix", "url", "source", "supportContact");

    private static final String NOT_KNOWN = "not known";
    private static final String NOT_GIVEN = "not given by GitHub";

    private final SecretScanningProperties properties;
    private final Map<Action, MessageTemplate> alerts;
    private final MessageTemplate ownerMessage;

    public NotificationPolicy(SecretScanningProperties properties) {
        this.properties = properties;
        this.alerts = Map.of(
            Action.REVOKED, alert("alert-revoked"), Action.NOT_REVOKED, alert("alert-not-revoked"), Action.UNKNOWN, alert("alert-unknown"),
            Action.FAILED, alert("alert-failed")
        );
        this.ownerMessage = MessageTemplate.load("notify/owner-revoked.txt", OWNER_VALUES);
    }

    private static MessageTemplate alert(String name) {
        return MessageTemplate.load("notify/" + name + ".txt", ALERT_VALUES);
    }

    /** The alert and, when the owner may be told, the owner's message; nothing for an outcome nobody hears about. */
    public List<Notification> notificationsFor(Outcome outcome) {
        MessageTemplate alert = alerts.get(outcome.action());
        if (alert == null) {
            return List.of();
        }
        OwnerDecision decision = ownerDecision(outcome);
        List<Notification> notifications = new ArrayList<>();
        notifications
            .add(notification(properties.alertRecipients(), alert.render(alertValues(outcome, decision)), Audience.ALERT, outcome));
        if (decision instanceof Told(String email)) {
            notifications.add(notification(List.of(email), ownerMessage.render(ownerValues(outcome)), Audience.OWNER, outcome));
        }
        return List.copyOf(notifications);
    }

    private OwnerDecision ownerDecision(Outcome outcome) {
        if (!(outcome.token().classification() instanceof Recognised type) || outcome.owner().isEmpty()) {
            return new NotTold("no: no owner is known");
        }
        if (outcome.action() != Action.REVOKED) {
            return new NotTold("no: owners are told only about tokens that were revoked");
        }
        Owner owner = outcome.owner().get();
        if (!type.notifyOwner()) {
            return new NotTold("no: notify-owner is off for the " + type.name() + " type");
        }
        if (owner.email().isEmpty()) {
            return new NotTold("no: PSAMA has no email address for the owner");
        }
        if (type.format() == Format.JWT && !owner.connectionId().filter(properties.ownerEmail().connections()::contains).isPresent()) {
            return new NotTold(
                owner.connectionId().map(id -> "no: the owner's connection " + id + " is not in owner-email.connections")
                    .orElse("no: PSAMA has no connection for the owner")
            );
        }
        return new Told(owner.email().get());
    }

    private Map<String, String> alertValues(Outcome outcome, OwnerDecision decision) {
        Optional<Owner> owner = outcome.owner();
        Optional<String> psamaDisplayPrefix = outcome.psamaDisplayPrefix().filter(prefix -> !prefix.isBlank());
        String ownerTold = switch (decision) {
            case Told told -> "yes, a separate message is being sent to the owner; a failed send is logged with this SHA-256";
            case NotTold(String reason) -> reason;
        };
        Map<String, String> values = new HashMap<>();
        values.put("deploymentName", deploymentName());
        values.put("typeName", outcome.typeName().orElse(NOT_KNOWN));
        values.put("displayPrefix", psamaDisplayPrefix.orElse(outcome.token().display()));
        values.put(
            "displayPrefixSource", psamaDisplayPrefix.isPresent() ? "PSAMA's display prefix" : "the service's display form; PSAMA gave none"
        );
        values.put("sha256", outcome.token().sha256());
        values.put("url", fromGitHub(outcome, outcome.url()));
        values.put("source", fromGitHub(outcome, outcome.source()));
        values.put("ownerName", owner.flatMap(Owner::name).orElse(NOT_KNOWN));
        values.put("ownerEmail", owner.flatMap(Owner::email).orElse(NOT_KNOWN));
        values.put("ownerConnection", owner.flatMap(Owner::connectionId).orElse(NOT_KNOWN));
        values.put("ownerTold", ownerTold);
        values.put("runbookUrl", orElse(properties.runbookUrl(), "not configured"));
        return values;
    }

    private Map<String, String> ownerValues(Outcome outcome) {
        Map<String, String> values = new HashMap<>();
        values.put("deploymentName", deploymentName());
        values.put("displayPrefix", outcome.token().display());
        values.put("url", fromGitHub(outcome, outcome.url()));
        values.put("source", fromGitHub(outcome, outcome.source()));
        values.put("supportContact", orElse(properties.supportContact(), "the team that runs " + deploymentName()));
        return values;
    }

    private String deploymentName() {
        return orElse(properties.deploymentName(), "PIC-SURE");
    }

    /** GitHub's URL or source, with any copy of the token in it replaced by the token's display form. */
    private static String fromGitHub(Outcome outcome, Optional<String> value) {
        return value.map(text -> text.replace(outcome.token().value(), outcome.token().display())).orElse(NOT_GIVEN);
    }

    private static String orElse(String setting, String fallback) {
        return setting == null || setting.isBlank() ? fallback : setting;
    }

    private static Notification notification(List<String> recipients, MessageTemplate message, Audience audience, Outcome outcome) {
        return new Notification(
            recipients, message.subject(), message.body(), audience, outcome.action(), outcome.token().display(), outcome.token().sha256()
        );
    }

    private sealed interface OwnerDecision {
    }

    private record Told(String email) implements OwnerDecision {
    }

    private record NotTold(String reason) implements OwnerDecision {
    }
}
