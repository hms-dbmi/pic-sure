package edu.harvard.dbmi.avillach.secretscanning.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The service's settings, bound from {@code secret-scanning} in application.yml. Field constraints are checked by bean validation; the
 * compact constructor checks that token prefixes don't collide, because a token must match exactly one type.
 *
 * @param github where GitHub's signing keys are fetched and how long they are cached
 * @param psama the local PSAMA and the application token the service calls it with
 * @param autoRevoke whether a leaked token is revoked when its type does not say
 * @param types token types by name, each matched by its prefix
 * @param ownerEmail which owners of JWT-backed tokens may be emailed
 * @param alertRecipients addresses every alert goes to
 * @param notifiers email notifiers
 * @param requireNotifier whether startup fails when no notifier other than the log notifier is configured
 * @param responseDeadline how long processing may run before GitHub is answered
 * @param deploymentName the name alerts and owner emails give this deployment, blank for none
 * @param runbookUrl the runbook link in every alert, blank for none
 * @param supportContact who an owner email tells the owner to contact, blank for none
 */
@Validated
@ConfigurationProperties(prefix = "secret-scanning")
public record SecretScanningProperties(
    @Valid @NotNull GitHub github, @Valid @NotNull Psama psama, @Valid @NotNull AutoRevoke autoRevoke,
    @DefaultValue Map<String, @Valid @NotNull TokenType> types, @Valid @NotNull OwnerEmail ownerEmail,
    @DefaultValue List<@NotBlank @Email String> alertRecipients, @Valid @NotNull Notifiers notifiers, boolean requireNotifier,
    @NotNull Duration responseDeadline, @DefaultValue("") String deploymentName, @DefaultValue("") String runbookUrl,
    @DefaultValue("") String supportContact
) {

    public SecretScanningProperties {
        types = Map.copyOf(types);
        alertRecipients = List.copyOf(alertRecipients);
        checkPrefixesAreDistinct(types);
    }

    /** Whether a leaked token of this type is revoked: the type's own setting, or the default when it has none. */
    public boolean autoRevokeFor(TokenType type) {
        return type.autoRevoke() != null ? type.autoRevoke() : autoRevoke.byDefault();
    }

    private static void checkPrefixesAreDistinct(Map<String, TokenType> types) {
        var named = types.entrySet().stream().filter(e -> e.getValue().prefix() != null && !e.getValue().prefix().isBlank()).toList();
        for (var a : named) {
            for (var b : named) {
                if (a == b) {
                    continue;
                }
                String prefixA = a.getValue().prefix();
                String prefixB = b.getValue().prefix();
                if (prefixA.equals(prefixB)) {
                    throw new IllegalStateException(
                        "secret-scanning.types: " + a.getKey() + " and " + b.getKey() + " have the same prefix " + prefixA
                    );
                }
                if (prefixB.startsWith(prefixA)) {
                    throw new IllegalStateException(
                        "secret-scanning.types: the prefix " + prefixA + " of " + a.getKey() + " is the start of the prefix " + prefixB
                            + " of " + b.getKey()
                    );
                }
            }
        }
    }

    /**
     * @param keysUrl GitHub's secret scanning signing-key endpoint
     * @param token GitHub token that raises the endpoint's rate limit, blank for none
     * @param keyCacheTtl how long fetched keys are trusted before a refresh
     */
    public record GitHub(@NotNull URI keysUrl, String token, @NotNull Duration keyCacheTtl) {
    }

    /**
     * @param baseUrl PSAMA's base URL, ending in {@code /auth}
     * @param applicationToken token of the {@code SECRET_SCANNING} PSAMA application
     */
    public record Psama(@NotNull URI baseUrl, @NotBlank String applicationToken) {
    }

    /** @param byDefault whether a type without its own {@code auto-revoke} setting is revoked */
    public record AutoRevoke(@Name("default") boolean byDefault) {
    }

    /**
     * @param prefix the start of every token of this type
     * @param psamaType the type PSAMA's leaked-token endpoints know it by
     * @param format the shape a token must have after its prefix
     * @param autoRevoke whether to revoke it, or null to use {@code auto-revoke.default}
     * @param notifyOwner whether the token's owner may be emailed
     */
    public record TokenType(
        @NotBlank String prefix, @NotBlank String psamaType, @NotNull Format format, Boolean autoRevoke, boolean notifyOwner
    ) {
    }

    /** The shape of a token after its prefix. */
    public enum Format {
        API_KEY_CHECKSUM, JWT
    }

    /** @param connections PSAMA connection ids whose users are emailed about their leaked JWTs */
    public record OwnerEmail(@DefaultValue List<@NotBlank String> connections) {

        public OwnerEmail {
            connections = List.copyOf(connections);
        }
    }

    /** @param smtp the SMTP notifier */
    public record Notifiers(@Valid @NotNull Smtp smtp) {
    }

    /**
     * @param host SMTP server; blank turns the notifier off
     * @param port SMTP port
     * @param username SMTP user, blank for none
     * @param password SMTP password, blank for none
     * @param from sender address; blank turns the notifier off
     */
    public record Smtp(String host, int port, String username, String password, @Email String from) {
    }
}
