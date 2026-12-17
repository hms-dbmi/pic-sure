package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.Base64;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Turns a stored {@link UiView} into the document the browser fetches: {@code {"items": [...]}}, one item per piece of output, in the order
 * the cell produced it. The sandbox is untrusted, so this is an allowlist. Only these kinds leave it, each carrying nothing but strings,
 * numbers, booleans and nulls: <ul> <li>{@code text}: {@code {kind, stream?, text}}; consecutive output of one stream is joined. Always
 * plain text.</li> <li>{@code table}: {@code {kind, columns: [{name, dtype}], rows, totalRows, truncated}}, cut at the row limit.</li>
 * <li>{@code figure}: {@code {kind, png, alt?}}, the base64 of a PNG that starts with the PNG signature, has a sane IHDR header and is
 * within the size and pixel limits.</li> <li>{@code error}: {@code {kind, ename, evalue, traceback}}, up to the text limit; a cut ends in a
 * {@code ... truncated} line.</li> <li>{@code withheld}: {@code {kind, type, reason}} for anything else (HTML, SVG, scripts, widgets, a bad
 * PNG or table). Never any content.</li> </ul> Nothing here parses or interprets what the sandbox sent beyond that. A result of an allowed
 * type that fails its check is withheld, not repaired.
 */
public final class ViewRenderer {

    public static final String TABLE_MIME = ModelViewGate.TABLE_MIME;
    public static final String PNG_MIME = ModelViewGate.PNG_MIME;
    public static final String TEXT_MIME = ModelViewGate.TEXT_MIME;

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final int MAX_TYPE_CHARS = 100;
    private static final int MAX_ALT_CHARS = 300;
    /** Where a PNG's width and height sit: the IHDR chunk's type is at 12, its two big-endian ints at 16 and 20. */
    private static final byte[] PNG_IHDR = {'I', 'H', 'D', 'R'};
    private static final int PNG_HEADER_BYTES = 24;
    /** Added where text, an error value or a traceback was cut, so the researcher can tell it is not whole. */
    static final String TRUNCATED_NOTE = "... truncated";

    /**
     * @param maxImageBytes the largest PNG shown, decoded; a larger one is withheld
     * @param maxTableRows the most table rows shown; further rows are cut and {@code truncated} is true
     * @param maxTextChars the most characters of one text item, of one error's name or value, or of one error's traceback; text beyond it
     *        is cut
     * @param maxImagePixels the most pixels (width times height) a PNG may declare; a larger one is withheld, since a small file can
     *        declare an image the browser cannot decode
     */
    public record Limits(int maxImageBytes, int maxTableRows, int maxTextChars, long maxImagePixels) {

        public Limits {
            if (maxImageBytes < 1 || maxTableRows < 1 || maxTextChars < 1 || maxImagePixels < 1) {
                throw new IllegalArgumentException(
                    "View limits (picsure.ai.workbench.view.max-image-bytes, max-table-rows, max-text-chars, max-image-pixels) must be positive."
                );
            }
        }

        public static Limits defaults() {
            return new Limits(5 * 1024 * 1024, 10_000, 1_000_000, 25_000_000L);
        }
    }

    private final Limits limits;

    public ViewRenderer(Limits limits) {
        this.limits = limits;
    }

    public ObjectNode render(UiView view) {
        ObjectNode document = JSON.objectNode();
        ArrayNode items = document.putArray("items");
        StringBuilder pending = null;
        String pendingStream = null;
        for (SandboxMessage message : view.messages()) {
            if (message instanceof SandboxMessage.Stream stream && stream.text() != null && isStream(stream.stream())) {
                if (pending != null && !stream.stream().equals(pendingStream)) {
                    items.add(text(pendingStream, pending));
                    pending = null;
                }
                if (pending == null) {
                    pending = new StringBuilder();
                    pendingStream = stream.stream();
                }
                if (pending.length() <= limits.maxTextChars()) {
                    pending.append(stream.text());
                }
                continue;
            }
            if (pending != null) {
                items.add(text(pendingStream, pending));
                pending = null;
            }
            items.add(item(message));
        }
        if (pending != null) {
            items.add(text(pendingStream, pending));
        }
        return document;
    }

    private static boolean isStream(String stream) {
        return "stdout".equals(stream) || "stderr".equals(stream);
    }

    private ObjectNode item(SandboxMessage message) {
        return switch (message) {
            case SandboxMessage.Stream stream -> withheld("stream", "Output of an unknown stream was withheld.");
            case SandboxMessage.Result result -> result(result);
            case SandboxMessage.Error error -> error(error);
            case SandboxMessage.Unknown unknown -> withheld(unknown.type(), "This kind of output cannot be shown safely.");
        };
    }

    private ObjectNode result(SandboxMessage.Result result) {
        String mime = result.mime();
        if (TEXT_MIME.equals(mime) && result.body() != null && result.body().isTextual()) {
            return text(null, new StringBuilder(result.body().textValue()));
        }
        if (PNG_MIME.equals(mime)) {
            return figure(result.body(), result.description());
        }
        if (TABLE_MIME.equals(mime)) {
            return table(result.body());
        }
        return withheld(mime, "This kind of output cannot be shown safely.");
    }

    private ObjectNode text(String stream, StringBuilder text) {
        ObjectNode out = JSON.objectNode();
        out.put("kind", "text");
        if (stream != null) {
            out.put("stream", stream);
        }
        boolean cut = text.length() > limits.maxTextChars();
        out.put("text", cut ? text.substring(0, limits.maxTextChars()) + "\n" + TRUNCATED_NOTE : text.toString());
        if (cut) {
            out.put("truncated", true);
        }
        return out;
    }

    private ObjectNode table(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("columns").isArray() || !body.path("rows").isArray()) {
            return withheld("table", "The table was not in a form that can be shown.");
        }
        ArrayNode columns = JSON.arrayNode();
        for (JsonNode column : body.get("columns")) {
            if (!column.isObject() || !column.path("name").isTextual() || !column.path("dtype").isTextual()) {
                return withheld("table", "The table was not in a form that can be shown.");
            }
            columns.addObject().put("name", column.get("name").textValue()).put("dtype", column.get("dtype").textValue());
        }
        ArrayNode source = (ArrayNode) body.get("rows");
        int keep = Math.min(source.size(), limits.maxTableRows());
        ArrayNode rows = JSON.arrayNode();
        for (int i = 0; i < keep; i++) {
            JsonNode row = source.get(i);
            if (!row.isArray() || row.size() != columns.size()) {
                return withheld("table", "The table was not in a form that can be shown.");
            }
            for (JsonNode cell : row) {
                if (!cell.isValueNode() || cell.isBinary() || cell.isPojo()) {
                    return withheld("table", "The table held values that cannot be shown.");
                }
            }
            rows.add(row);
        }
        long reported = body.path("totalRows").canConvertToLong() ? body.path("totalRows").asLong() : source.size();
        long total = Math.max(reported, source.size());
        ObjectNode out = JSON.objectNode();
        out.put("kind", "table");
        out.set("columns", columns);
        out.set("rows", rows);
        out.put("totalRows", total);
        out.put("truncated", total > rows.size());
        return out;
    }

    private ObjectNode figure(JsonNode body, JsonNode description) {
        if (!validPng(body)) {
            return withheld("image/png", "The figure was not a valid image within the size limit.");
        }
        ObjectNode out = JSON.objectNode();
        out.put("kind", "figure");
        out.put("png", body.textValue());
        String alt = altText(description);
        if (alt != null) {
            out.put("alt", alt);
        }
        return out;
    }

    private boolean validPng(JsonNode body) {
        if (body == null || !body.isTextual() || body.textValue().length() > (long) limits.maxImageBytes() * 4 / 3 + 8) {
            return false;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(body.textValue());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (bytes.length > limits.maxImageBytes() || bytes.length < PNG_HEADER_BYTES) {
            return false;
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (bytes[i] != PNG_SIGNATURE[i]) {
                return false;
            }
        }
        for (int i = 0; i < PNG_IHDR.length; i++) {
            if (bytes[12 + i] != PNG_IHDR[i]) {
                return false;
            }
        }
        long width = Integer.toUnsignedLong(bigEndianInt(bytes, 16));
        long height = Integer.toUnsignedLong(bigEndianInt(bytes, 20));
        // Divide rather than multiply: two unsigned 32-bit sides can overflow a long and wrap the product negative.
        return width > 0 && height > 0 && width <= limits.maxImagePixels() / height;
    }

    private static int bigEndianInt(byte[] bytes, int at) {
        return (bytes[at] & 0xFF) << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8 | (bytes[at + 3] & 0xFF);
    }

    /** The figure's title and axis labels, joined, or null when it reported none. */
    private static String altText(JsonNode description) {
        if (description == null || !description.isObject()) {
            return null;
        }
        StringBuilder alt = new StringBuilder();
        append(alt, description.get("title"));
        if (description.path("axes").isArray()) {
            for (JsonNode axis : description.get("axes")) {
                append(alt, axis.get("title"));
                append(alt, axis.get("xlabel"));
                append(alt, axis.get("ylabel"));
            }
        }
        if (alt.isEmpty()) {
            return null;
        }
        return alt.length() > MAX_ALT_CHARS ? alt.substring(0, MAX_ALT_CHARS) : alt.toString();
    }

    private static void append(StringBuilder into, JsonNode label) {
        if (label != null && label.isTextual() && !label.textValue().isBlank()) {
            if (!into.isEmpty()) {
                into.append("; ");
            }
            into.append(label.textValue().strip());
        }
    }

    private ObjectNode error(SandboxMessage.Error error) {
        ObjectNode out = JSON.objectNode();
        out.put("kind", "error");
        boolean cut = false;
        out.put("ename", clip(error.ename()));
        out.put("evalue", clip(error.evalue()));
        cut |= isCut(error.ename()) || isCut(error.evalue());
        ArrayNode traceback = out.putArray("traceback");
        long left = limits.maxTextChars();
        List<String> lines = error.traceback();
        for (String line : lines) {
            if (line.length() > left) {
                if (left > 0) {
                    traceback.add(line.substring(0, (int) left));
                }
                traceback.add(TRUNCATED_NOTE);
                cut = true;
                break;
            }
            left -= line.length();
            traceback.add(line);
        }
        if (cut) {
            out.put("truncated", true);
        }
        return out;
    }

    private boolean isCut(String value) {
        return value != null && value.length() > limits.maxTextChars();
    }

    /** The value, or its first {@code maxTextChars} characters and the truncation note when longer; null becomes blank. */
    private String clip(String value) {
        if (value == null) {
            return "";
        }
        return isCut(value) ? value.substring(0, limits.maxTextChars()) + " " + TRUNCATED_NOTE : value;
    }

    private static ObjectNode withheld(String type, String reason) {
        ObjectNode out = JSON.objectNode();
        out.put("kind", "withheld");
        String clean = type == null ? "unknown" : type.strip();
        out.put("type", clean.length() > MAX_TYPE_CHARS ? clean.substring(0, MAX_TYPE_CHARS) : clean);
        out.put("reason", reason);
        return out;
    }
}
