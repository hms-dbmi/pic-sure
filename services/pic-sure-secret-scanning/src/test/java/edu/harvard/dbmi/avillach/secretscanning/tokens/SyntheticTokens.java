package edu.harvard.dbmi.avillach.secretscanning.tokens;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Synthetic tokens for tests. JWTs are built here at run time so that no JWT-shaped literal sits in the source for scanners to flag. */
public final class SyntheticTokens {

    /** Minted by running PSAMA's {@code ApiKeyService.checksum} over a fixed body; reused from the old Go port's tests. */
    public static final String USER_KEY = "picsure_u_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju";

    static final String HEADER = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
    static final String PAYLOAD = encode("{\"sub\":\"synthetic-user\"}");
    static final String SIGNATURE = encode("synthetic-signature-bytes");

    private SyntheticTokens() {}

    public static String jwt(String prefix) {
        return prefix + HEADER + "." + PAYLOAD + "." + SIGNATURE;
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
