package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.AutoRevoke;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.OwnerEmail;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.TokenType;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.tokens.LeakedToken;
import edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens;
import edu.harvard.dbmi.avillach.secretscanning.tokens.TokenTypeRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class NotificationPolicyTest {

    private static final String URL = "https://github.com/example/repo/blob/main/leak.txt";
    private static final String ALERT_RECIPIENT = "security@example.org";
    private static final String OWNER_EMAIL = "owner@example.org";

    private static final String API_KEY = SyntheticTokens.USER_KEY;
    private static final String LONG_TERM = SyntheticTokens.jwt("picsure_l_");
    private static final String INTROSPECTION = SyntheticTokens.jwt("picsure_i_");

    private static final Owner KEY_OWNER = new Owner(Optional.of("Synthetic Owner"), Optional.of(OWNER_EMAIL), Optional.empty());
    private static final Owner KEY_OWNER_WITHOUT_EMAIL = new Owner(Optional.of("Synthetic Owner"), Optional.empty(), Optional.empty());
    private static final Owner FENCE_USER = new Owner(Optional.of("Synthetic Owner"), Optional.of(OWNER_EMAIL), Optional.of("fence"));
    private static final Owner RAS_USER = new Owner(Optional.of("Synthetic Owner"), Optional.of(OWNER_EMAIL), Optional.of("ras"));
    private static final Owner USER_WITHOUT_CONNECTION =
        new Owner(Optional.of("Synthetic Owner"), Optional.of(OWNER_EMAIL), Optional.empty());

    private static final SecretScanningProperties PROPERTIES = new SecretScanningProperties(
        null, null, new AutoRevoke(true),
        Map.of(
            "api-key-user", new TokenType("picsure_u_", "api-key", Format.API_KEY_CHECKSUM, null, true), "long-term",
            new TokenType("picsure_l_", "long-term-token", Format.JWT, null, true), "introspection",
            new TokenType("picsure_i_", "introspection-token", Format.JWT, null, false)
        ), new OwnerEmail(List.of("fence")), List.of(ALERT_RECIPIENT), null, false, null, "Test Deployment",
        "https://runbook.example.org/secret-scanning", "help@example.org"
    );
    private static final TokenTypeRegistry REGISTRY = new TokenTypeRegistry(PROPERTIES);

    private final NotificationPolicy policy = new NotificationPolicy(PROPERTIES);

    static LeakedToken token(String value) {
        return new LeakedToken(value, REGISTRY.classify(value));
    }

    private static Outcome outcome(String token, Action action, Owner owner) {
        return new Outcome(token(token), action, Optional.of(owner), Optional.of("3tr27SAb"), Optional.of(URL), Optional.of("commit"));
    }

    private static Outcome withoutOwner(String token, Action action) {
        return new Outcome(token(token), action, Optional.empty(), Optional.empty(), Optional.of(URL), Optional.of("commit"));
    }

    static Stream<Arguments> policyTable() {
        return Stream.of(
            arguments(outcome(API_KEY, Action.REVOKED, KEY_OWNER), List.of(Audience.ALERT, Audience.OWNER), "Leaked token revoked"),
            arguments(
                outcome(API_KEY, Action.NOT_REVOKED, KEY_OWNER), List.of(Audience.ALERT), "Leaked token NOT revoked, revoke it manually"
            ), arguments(withoutOwner(API_KEY, Action.UNKNOWN), List.of(Audience.ALERT), "Unknown leaked token"),
            arguments(withoutOwner(API_KEY, Action.FAILED), List.of(Audience.ALERT), "Could not process a leaked token"),
            arguments(outcome(API_KEY, Action.INACTIVE, KEY_OWNER), List.of(), null),
            arguments(withoutOwner("not-one-of-ours", Action.NOT_OURS), List.of(), null)
        );
    }

    @ParameterizedTest
    @MethodSource
    void policyTable(Outcome outcome, List<Audience> audiences, String alertSubject) {
        List<Notification> notifications = policy.notificationsFor(outcome);

        assertThat(notifications).extracting(Notification::audience).containsExactlyElementsOf(audiences);
        if (alertSubject != null) {
            Notification alert = notifications.getFirst();
            assertThat(alert.recipients()).containsExactly(ALERT_RECIPIENT);
            assertThat(alert.subject()).startsWith("[Test Deployment] " + alertSubject + ": " + outcome.typeName().orElseThrow());
            assertThat(alert.action()).isEqualTo(outcome.action());
            assertThat(alert.sha256()).isEqualTo(outcome.token().sha256());
        }
    }

    static Stream<Arguments> ownerRule() {
        return Stream.of(
            arguments(API_KEY, KEY_OWNER, "yes, a separate message is being sent to the owner; a failed send is logged with this SHA-256"),
            arguments(API_KEY, KEY_OWNER_WITHOUT_EMAIL, "no: PSAMA has no email address for the owner"),
            arguments(
                LONG_TERM, FENCE_USER, "yes, a separate message is being sent to the owner; a failed send is logged with this SHA-256"
            ), arguments(LONG_TERM, RAS_USER, "no: the owner's connection ras is not in owner-email.connections"),
            arguments(LONG_TERM, USER_WITHOUT_CONNECTION, "no: PSAMA has no connection for the owner"),
            arguments(INTROSPECTION, FENCE_USER, "no: notify-owner is off for the introspection type")
        );
    }

    @ParameterizedTest
    @MethodSource
    void ownerRule(String token, Owner owner, String ownerTold) {
        List<Notification> notifications = policy.notificationsFor(outcome(token, Action.REVOKED, owner));

        assertThat(notifications.getFirst().body()).contains("Owner told: " + ownerTold + "\n");
        if (ownerTold.startsWith("yes")) {
            assertThat(notifications).hasSize(2);
            assertThat(notifications.get(1).recipients()).containsExactly(OWNER_EMAIL);
        } else {
            assertThat(notifications).extracting(Notification::audience).containsExactly(Audience.ALERT);
        }
    }

    @Test
    void anAlertNotAboutARevokedTokenSaysTheOwnerIsToldOnlyAboutRevokedOnes() {
        Notification alert = policy.notificationsFor(outcome(API_KEY, Action.NOT_REVOKED, KEY_OWNER)).getFirst();

        assertThat(alert.body()).contains("Owner told: no: owners are told only about tokens that were revoked\n");
    }

    @Test
    void theAlertCarriesEverythingAnAdminNeeds() {
        Outcome outcome = outcome(LONG_TERM, Action.REVOKED, FENCE_USER);

        String body = policy.notificationsFor(outcome).getFirst().body();

        assertThat(body).contains(
            "Deployment: Test Deployment\n", "Token type: long-term\n", "Display prefix: 3tr27SAb (PSAMA's display prefix)\n",
            "SHA-256: " + outcome.token().sha256() + "\n", "Found at: " + URL + "\n", "GitHub source: commit\n",
            "Owner name: Synthetic Owner\n", "Owner email: " + OWNER_EMAIL + "\n", "Owner connection: fence\n",
            "Runbook: https://runbook.example.org/secret-scanning"
        ).doesNotContain(LONG_TERM);
    }

    @Test
    void withoutPsamasDisplayPrefixTheAlertUsesTheServicesDisplayFormAndSaysSo() {
        Outcome outcome = withoutOwner(API_KEY, Action.UNKNOWN);

        String body = policy.notificationsFor(outcome).getFirst().body();

        assertThat(body).contains("Display prefix: " + outcome.token().display() + " (the service's display form; PSAMA gave none)\n");
    }

    @Test
    void missingValuesReadAsMissing() {
        Outcome outcome =
            new Outcome(token(API_KEY), Action.FAILED, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

        String body = policy.notificationsFor(outcome).getFirst().body();

        assertThat(body).contains(
            "Found at: not given by GitHub\n", "GitHub source: not given by GitHub\n", "Owner name: not known\n",
            "Owner email: not known\n", "Owner told: no: no owner is known\n"
        ).doesNotContain("null", "Optional");
    }

    @Test
    void theOwnerMessageSaysWhatLeakedAndWhereButNothingElse() {
        Outcome outcome = outcome(API_KEY, Action.REVOKED, KEY_OWNER);

        Notification owner = policy.notificationsFor(outcome).get(1);

        assertThat(owner.subject() + owner.body()).contains(outcome.token().display(), URL, "help@example.org")
            .doesNotContain(API_KEY, outcome.token().sha256(), ALERT_RECIPIENT);
    }

    @Test
    void aCopyOfTheTokenInGitHubsUrlOrSourceIsReplacedByItsDisplayForm() {
        LeakedToken token = token(API_KEY);
        Outcome outcome = new Outcome(
            token, Action.REVOKED, Optional.of(KEY_OWNER), Optional.of("3tr27SAb"), Optional.of(URL + "/" + API_KEY),
            Optional.of("commit " + API_KEY)
        );

        List<Notification> notifications = policy.notificationsFor(outcome);

        assertThat(notifications).extracting(Notification::audience).containsExactly(Audience.ALERT, Audience.OWNER);
        assertThat(notifications).allSatisfy(
            notification -> assertThat(notification.body())
                .contains("Found at: " + URL + "/" + token.display() + "\n", "GitHub source: commit " + token.display() + "\n")
                .doesNotContain(API_KEY)
        );
    }

    @Test
    void blankSettingsReadAsMissing() {
        var blank = new SecretScanningProperties(
            null, null, new AutoRevoke(true), PROPERTIES.types(), PROPERTIES.ownerEmail(), List.of(), null, false, null, "", " ", ""
        );
        List<Notification> notifications = new NotificationPolicy(blank).notificationsFor(outcome(API_KEY, Action.REVOKED, KEY_OWNER));

        assertThat(notifications.getFirst().subject()).startsWith("[PIC-SURE] Leaked token revoked");
        assertThat(notifications.getFirst().body()).contains("Deployment: PIC-SURE\n", "Runbook: not configured");
        assertThat(notifications.get(1).subject()).startsWith("Your PIC-SURE token");
        assertThat(notifications.get(1).body()).contains("contact the team that runs PIC-SURE.");
    }
}
