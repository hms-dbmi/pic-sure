package edu.harvard.dbmi.avillach.secretscanning.tokens;

import com.fasterxml.jackson.annotation.JsonValue;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.NotOurs;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A token GitHub reported, with the two forms that are safe to log or email in place of it. Neither {@link #toString()} nor JSON
 * serialisation, which structured log arguments use, prints the token.
 *
 * @param value the raw token, only for sending to PSAMA
 * @param classification what the token is, from {@link TokenTypeRegistry#classify(String)}
 */
public record LeakedToken(String value, Classification classification) {

    private static final int API_KEY_DISPLAY_LENGTH = 8;
    private static final int JWT_DISPLAY_LENGTH = 8;
    private static final int NOT_OURS_DISPLAY_LENGTH = 12;

    public LeakedToken {
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(classification, "classification");
    }

    /** Lower-case hex SHA-256 of the token's UTF-8 bytes, the form GitHub accepts as {@code token_hash}. */
    public String sha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the JDK", e);
        }
    }

    /**
     * A short form that identifies the token without revealing it. For an API key, the prefix and the first 8 characters of the body: PSAMA
     * stores those 8 characters, without the prefix, as the key's {@code display_prefix}. For a JWT, the prefix and the last 8 characters
     * of the signature, since every header starts {@code eyJ}. For a token that is not ours, its first 12 characters at most, and never
     * more than half of it.
     */
    public String display() {
        return switch (classification) {
            case Recognised type -> type.prefix() + switch (type.format()) {
                case API_KEY_CHECKSUM -> value.substring(type.prefix().length(), type.prefix().length() + API_KEY_DISPLAY_LENGTH);
                case JWT -> value.substring(Math.max(value.lastIndexOf('.') + 1, value.length() - JWT_DISPLAY_LENGTH));
            };
            case NotOurs ignored -> value.substring(0, Math.min(value.length() / 2, NOT_OURS_DISPLAY_LENGTH));
        };
    }

    @JsonValue
    @Override
    public String toString() {
        return "LeakedToken[display=" + display() + ", sha256=" + sha256() + "]";
    }
}
