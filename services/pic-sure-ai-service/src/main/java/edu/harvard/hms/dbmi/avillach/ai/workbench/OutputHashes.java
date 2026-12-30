package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Hashes of what one cell sent back, kept to compare a replay with the original run. Never shown to the model or the browser.
 *
 * @param strict hash of the text, tables, errors and unknown types: everything but figures
 * @param figures hash of the figures' PNG bytes, kept apart because PNG bytes can differ between runs on the same data
 */
public record OutputHashes(String strict, String figures) {

    private static final ObjectMapper CANONICAL = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final String PNG = "image/png";
    /** Where the kernel says a warning came from. The folder is named after its process, which is new on every run. */
    private static final Pattern CELL_FILE = Pattern.compile("/tmp/ipykernel_\\d+/");

    /** When a statsmodels summary was made, printed or as HTML: {@code Date: Wed, 30 Dec 2026} and {@code Time: 19:27:34}. */
    private static final Pattern SUMMARY_CLOCK = Pattern
        .compile("(Date:|Time:)(?:\\s|</?t[hdr][^>]{0,40}>){1,60}(?:[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4}|\\d{2}:\\d{2}:\\d{2})");

    /**
     * Hashes a cell's messages. Each part is length-prefixed, so moving a boundary between two parts changes the hash. An error counts by
     * its type and message only: its traceback carries paths and terminal colour codes that differ between runs. Printed text counts as one
     * part for each stream, because where the kernel cuts it into messages depends on timing.
     */
    public static OutputHashes of(List<SandboxMessage> messages) {
        MessageDigest strict = sha256();
        MessageDigest figures = sha256();
        Map<String, StringBuilder> printed = new TreeMap<>();
        for (SandboxMessage message : messages) {
            if (message instanceof SandboxMessage.Stream stream) {
                printed.computeIfAbsent(String.valueOf(stream.stream()), name -> new StringBuilder())
                    .append(stream.text() == null ? "" : stream.text());
            } else if (message instanceof SandboxMessage.Result result) {
                if (PNG.equals(result.mime())) {
                    frame(figures, PNG, result.body() == null ? "" : result.body().asText());
                } else {
                    frame(strict, "result", result.mime(), withoutClock(canonical(result.body())));
                }
            } else if (message instanceof SandboxMessage.Error error) {
                frame(strict, "error", error.ename(), error.evalue());
            } else if (message instanceof SandboxMessage.Unknown unknown) {
                frame(strict, "unknown", unknown.type());
            }
        }
        printed.forEach((name, text) -> frame(strict, "stream", name, withoutClock(CELL_FILE.matcher(text).replaceAll("/tmp/ipykernel/"))));
        return new OutputHashes(HexFormat.of().formatHex(strict.digest()), HexFormat.of().formatHex(figures.digest()));
    }

    private static String withoutClock(String text) {
        return SUMMARY_CLOCK.matcher(text).replaceAll("$1");
    }

    private static void frame(MessageDigest digest, String... parts) {
        for (String part : parts) {
            byte[] bytes = (part == null ? "" : part).getBytes(StandardCharsets.UTF_8);
            digest.update((bytes.length + ":").getBytes(StandardCharsets.US_ASCII));
            digest.update(bytes);
        }
        digest.update((byte) '\n');
    }

    private static String canonical(JsonNode body) {
        try {
            return body == null ? "" : CANONICAL.writeValueAsString(CANONICAL.convertValue(body, Object.class));
        } catch (JsonProcessingException e) {
            return body.toString();
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
