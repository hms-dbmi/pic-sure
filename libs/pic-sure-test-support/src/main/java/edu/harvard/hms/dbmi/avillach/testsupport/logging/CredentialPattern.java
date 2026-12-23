package edu.harvard.hms.dbmi.avillach.testsupport.logging;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The credential shapes no log line may carry. Each is specific enough that ordinary log text, identifiers and display prefixes do not
 * match it.
 */
public enum CredentialPattern {
    /** An {@code Authorization} header value or any other {@code Bearer} credential of eight or more characters. */
    BEARER_TOKEN("a bearer token", "Bearer\\s+\\S{8,}"),
    /** A signed or unsigned JSON Web Token: a base64url JSON header, a payload and an optional signature, separated by dots. */
    JWT("a JWT", "eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*"),
    /** A PIC-SURE user, privileged or open-access session key, recognised by its {@code picsure_u_}, {@code _p_} or {@code _s_} prefix. */
    PICSURE_API_KEY("a PIC-SURE API key", "picsure_[ups]_[A-Za-z0-9_.-]{8,}"),
    /** An OAuth {@code access_token}, {@code id_token} or {@code refresh_token} JSON pair with a non-empty value. */
    OAUTH_TOKEN_PAIR("an OAuth token field", "\"(?:access_token|id_token|refresh_token)\"\\s*:\\s*\"[^\"]+\"");

    private final String description;
    private final Pattern pattern;

    CredentialPattern(String description, String regex) {
        this.description = description;
        this.pattern = Pattern.compile(regex);
    }

    /**
     * @return a short noun phrase for failure messages, for example {@code a bearer token}; never the matched text
     */
    public String description() {
        return description;
    }

    /**
     * Finds the first credential shape the text contains.
     *
     * @param text the text to scan; may be null
     * @return the first pattern, in declaration order, that matches anywhere in the text, or empty when none does or the text is null
     */
    public static Optional<CredentialPattern> firstMatch(String text) {
        if (text == null || text.length() < 8) {
            return Optional.empty();
        }
        for (CredentialPattern candidate : values()) {
            if (candidate.pattern.matcher(text).find()) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
