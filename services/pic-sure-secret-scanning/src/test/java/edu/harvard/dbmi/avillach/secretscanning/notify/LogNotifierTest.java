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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class LogNotifierTest {

    private static final String URL = "https://github.com/example/repo/blob/main/leak.txt";

    @Test
    void eachLineHasTheAudienceActionAndSafeFormsButNoUrlOrMessage(CapturedOutput output) {
        var properties = new SecretScanningProperties(
            null, null, new AutoRevoke(true),
            Map.of("api-key-user", new TokenType("picsure_u_", "api-key", Format.API_KEY_CHECKSUM, null, true)), new OwnerEmail(List.of()),
            List.of("security@example.org"), null, false, null, "Test Deployment", "", ""
        );
        var token = new LeakedToken(SyntheticTokens.USER_KEY, new TokenTypeRegistry(properties).classify(SyntheticTokens.USER_KEY));
        var owner = new Owner(Optional.of("Synthetic Owner"), Optional.of("owner@example.org"), Optional.empty());
        var outcome =
            new Outcome(token, Action.REVOKED, Optional.of(owner), Optional.of("3tr27SAb"), Optional.of(URL), Optional.of("gist_comment"));

        new NotificationPolicy(properties).notificationsFor(outcome).forEach(new LogNotifier()::send);

        assertThat(output.getOut()).contains(
            "Secret scanning notification to ALERT: action REVOKED, token " + token.display() + ", sha256 " + token.sha256()
                + ", recipients 1",
            "Secret scanning notification to OWNER: action REVOKED, token " + token.display()
        ).doesNotContain(URL, "gist_comment", "Synthetic Owner", "@example.org", "Test Deployment", SyntheticTokens.USER_KEY);
    }
}
