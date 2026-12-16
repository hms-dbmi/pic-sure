package edu.harvard.dbmi.avillach.secretscanning.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stands in for GitHub in tests: a P-256 key pair made when the test runs, signatures in the form GitHub sends, and the JSON GitHub's key
 * endpoint returns. No private key is ever written to a file.
 */
public final class GitHubTestSigner {

    private final KeyPair keyPair = generate("secp256r1");
    private final String keyIdentifier = sha256Hex(keyPair.getPublic().getEncoded());

    /** The value GitHub would send as {@code Github-Public-Key-Identifier}. */
    public String keyIdentifier() {
        return keyIdentifier;
    }

    /** The value GitHub would send as {@code Github-Public-Key-Signature} for this body: base64 of a DER ECDSA signature. */
    public String sign(byte[] body) {
        try {
            Signature ecdsa = Signature.getInstance("SHA256withECDSA");
            ecdsa.initSign(keyPair.getPrivate());
            ecdsa.update(body);
            return Base64.getEncoder().encodeToString(ecdsa.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String publicKeyPem() {
        return pem(keyPair.getPublic());
    }

    /** The body of GitHub's key endpoint when it lists these signers' keys. */
    public static String keyList(GitHubTestSigner... signers) {
        Map<String, String> pemByIdentifier = new LinkedHashMap<>();
        Arrays.stream(signers).forEach(signer -> pemByIdentifier.put(signer.keyIdentifier(), signer.publicKeyPem()));
        return keyList(pemByIdentifier);
    }

    /** The body of GitHub's key endpoint for any keys, usable or not. */
    public static String keyList(Map<String, String> pemByIdentifier) {
        List<Map<String, Object>> publicKeys = pemByIdentifier.entrySet().stream()
            .map(entry -> Map.<String, Object>of("key_identifier", entry.getKey(), "key", entry.getValue(), "is_current", true)).toList();
        try {
            return new ObjectMapper().writeValueAsString(Map.of("public_keys", publicKeys));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A fresh public key on another curve, in PEM, for lists that hold a key the service cannot use. */
    public static String publicKeyPemOnCurve(String curve) {
        return pem(generate(curve).getPublic());
    }

    private static String pem(PublicKey key) {
        String base64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(key.getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----\n";
    }

    private static KeyPair generate(String curve) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec(curve));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
