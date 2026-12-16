package edu.harvard.dbmi.avillach.secretscanning.github;

import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSigningKeys.KeyLookup;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Invalid;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.KeysUnavailable;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Verified;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.util.Base64;

/** Decides whether GitHub signed a request body, using the signing keys GitHub publishes. */
@Component
public class GitHubSignatureVerifier {

    private final GitHubSigningKeys signingKeys;

    GitHubSignatureVerifier(GitHubSigningKeys signingKeys) {
        this.signingKeys = signingKeys;
    }

    /**
     * Checks GitHub's ECDSA P-256 / SHA-256 signature over the request body.
     *
     * @param rawBody the body exactly as it arrived; parsing and re-serialising it breaks the signature
     * @param keyIdentifier the {@code Github-Public-Key-Identifier} header
     * @param signature the {@code Github-Public-Key-Signature} header: standard base64 of a DER ECDSA signature
     */
    public SignatureVerification verify(byte[] rawBody, String keyIdentifier, String signature) {
        if (!StringUtils.hasText(keyIdentifier) || !StringUtils.hasText(signature)) {
            return new Invalid(Reason.MISSING_HEADER);
        }
        byte[] derSignature;
        try {
            derSignature = Base64.getDecoder().decode(signature);
        } catch (IllegalArgumentException e) {
            return new Invalid(Reason.MALFORMED_SIGNATURE);
        }
        return switch (signingKeys.find(keyIdentifier)) {
            case KeyLookup.Unavailable unavailable -> new KeysUnavailable();
            case KeyLookup.Unknown unknown -> new Invalid(Reason.UNKNOWN_KEY);
            case KeyLookup.Found found -> check(found.key(), rawBody, derSignature);
        };
    }

    private static SignatureVerification check(PublicKey key, byte[] rawBody, byte[] derSignature) {
        try {
            Signature ecdsa = Signature.getInstance("SHA256withECDSA");
            ecdsa.initVerify(key);
            ecdsa.update(rawBody);
            return ecdsa.verify(derSignature) ? new Verified() : new Invalid(Reason.SIGNATURE_MISMATCH);
        } catch (SignatureException e) {
            return new Invalid(Reason.MALFORMED_SIGNATURE);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("The JDK cannot verify an ECDSA P-256 signature", e);
        }
    }
}
