package edu.harvard.dbmi.avillach.secretscanning.github;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The sample request from GitHub's partner program documentation, signed by GitHub's real key {@code bcb53661…}, with the key list GitHub
 * published on 2026-12-15. Both are public.
 */
public record GitHubSampleRequest(byte[] body, String keyIdentifier, String signature) {

    /** The key in that list which did not sign the sample. */
    public static final String OTHER_KEY_IDENTIFIER = "90a421169f0a406205f1563a953312f0be898d3c7b6c06b681aa86a874555f4a";

    /** Reads {@code sample-request.txt}: headers, a blank line, then exactly {@code Content-Length} bytes of body. */
    public static GitHubSampleRequest load() {
        byte[] file = resource("/github/sample-request.txt");
        String text = new String(file, StandardCharsets.ISO_8859_1);
        int bodyStart = text.indexOf("\n\n") + 2;
        String headers = text.substring(0, bodyStart);
        int contentLength = Integer.parseInt(header(headers, "Content-Length"));
        return new GitHubSampleRequest(
            Arrays.copyOfRange(file, bodyStart, bodyStart + contentLength), header(headers, "Github-Public-Key-Identifier"),
            header(headers, "Github-Public-Key-Signature")
        );
    }

    /** GitHub's key list of 2026-12-15, which holds the key that signed the sample and one that did not. */
    public static String keyList() {
        return new String(resource("/github/public-keys-2026-12-15.json"), StandardCharsets.UTF_8);
    }

    private static String header(String headers, String name) {
        return headers.lines().filter(line -> line.startsWith(name + ": ")).map(line -> line.substring(name.length() + 2)).findFirst()
            .orElseThrow();
    }

    private static byte[] resource(String path) {
        try (InputStream in = GitHubSampleRequest.class.getResourceAsStream(path)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
