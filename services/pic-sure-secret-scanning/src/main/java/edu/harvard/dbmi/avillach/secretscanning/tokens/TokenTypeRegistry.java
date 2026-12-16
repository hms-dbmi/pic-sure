package edu.harvard.dbmi.avillach.secretscanning.tokens;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.NotOurs;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * The configured token types, matched by prefix. GitHub's own {@code type} field plays no part: a token is classified by what it starts
 * with and whether the rest has its type's format.
 *
 * <p> The API key format follows PSAMA's {@code ApiKeyService}, which mints the keys: 43 base62 characters after the prefix, then a
 * 6-character base62 CRC32 of everything before it, most significant digit first. A valid checksum only filters out strings that merely
 * match the pattern; it proves nothing about whether the key exists.
 */
@Component
public class TokenTypeRegistry {

    private static final String BASE62_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int BODY_LENGTH = 43;
    private static final int CHECKSUM_LENGTH = 6;
    private static final Pattern API_KEY_AFTER_PREFIX = Pattern.compile("[0-9A-Za-z]{" + (BODY_LENGTH + CHECKSUM_LENGTH) + "}");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    private final List<Recognised> types;

    public TokenTypeRegistry(SecretScanningProperties properties) {
        types = properties.types().entrySet().stream().map(entry -> {
            var type = entry.getValue();
            return new Recognised(
                entry.getKey(), type.prefix(), type.format(), type.psamaType(), properties.autoRevokeFor(type), type.notifyOwner()
            );
        }).toList();
    }

    /** Which configured type the token is, or why it is none of them. */
    public Classification classify(String token) {
        return types.stream().filter(type -> token.startsWith(type.prefix())).findFirst()
            .<Classification>map(type -> hasFormat(token, type) ? type : new NotOurs(Reason.BAD_FORMAT))
            .orElseGet(() -> new NotOurs(Reason.UNKNOWN_PREFIX));
    }

    private static boolean hasFormat(String token, Recognised type) {
        String afterPrefix = token.substring(type.prefix().length());
        return switch (type.format()) {
            case API_KEY_CHECKSUM -> API_KEY_AFTER_PREFIX.matcher(afterPrefix).matches() && hasValidChecksum(token);
            case JWT -> JWT.matcher(afterPrefix).matches();
        };
    }

    private static boolean hasValidChecksum(String token) {
        int checksumStart = token.length() - CHECKSUM_LENGTH;
        return checksum(token.substring(0, checksumStart)).equals(token.substring(checksumStart));
    }

    private static String checksum(String value) {
        CRC32 crc = new CRC32();
        crc.update(value.getBytes(StandardCharsets.UTF_8));
        long remaining = crc.getValue();
        char[] digits = new char[CHECKSUM_LENGTH];
        for (int i = CHECKSUM_LENGTH - 1; i >= 0; i--) {
            digits[i] = BASE62_ALPHABET.charAt((int) (remaining % BASE62_ALPHABET.length()));
            remaining /= BASE62_ALPHABET.length();
        }
        return new String(digits);
    }
}
