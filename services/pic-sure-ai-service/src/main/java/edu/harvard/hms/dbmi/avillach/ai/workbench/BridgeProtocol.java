package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Done;
import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Output;
import edu.harvard.hms.dbmi.avillach.ai.workbench.BridgeEvent.Ready;

/**
 * The line-delimited JSON the bridge speaks (see {@code sandbox-image/bridge/bridge.py}). The bridge is hostile, so {@link #parse} accepts
 * only the closed set of messages below and fails on anything else; the caller kills the sandbox on a {@link ProtocolViolation}. A result
 * of a type the sandbox may not send is not a violation: it becomes {@link SandboxMessage.Unknown} so the gate withholds it and says so.
 */
public final class BridgeProtocol {

    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> ALLOWED_MIMES = Set.of(ModelViewGate.TABLE_MIME, ModelViewGate.PNG_MIME, ModelViewGate.TEXT_MIME);

    private final int maxLineBytes;

    /**
     * @param maxLineBytes the longest line accepted, in UTF-8 bytes. Sized for the largest allowed PNG as base64
     */
    public BridgeProtocol(int maxLineBytes) {
        if (maxLineBytes < 1) {
            throw new IllegalArgumentException("The line cap must be positive.");
        }
        this.maxLineBytes = maxLineBytes;
    }

    /**
     * @param line one line from the bridge, without its newline
     * @return the typed event
     * @throws ProtocolViolation for an oversized or malformed line, or a message type that is not in the protocol
     */
    public BridgeEvent parse(String line) throws ProtocolViolation {
        if (line.getBytes(StandardCharsets.UTF_8).length > maxLineBytes) {
            throw new ProtocolViolation("The sandbox sent a line over the size limit.");
        }
        JsonNode node;
        try {
            node = JSON.readTree(line);
        } catch (Exception e) {
            throw new ProtocolViolation("The sandbox sent a line that is not JSON.");
        }
        if (node == null || !node.isObject() || !node.path("type").isTextual()) {
            throw new ProtocolViolation("The sandbox sent a line that is not a message.");
        }
        return switch (node.get("type").asText()) {
            case "ready" -> ready(node);
            case "stream" -> new Output(
                cell(node), new SandboxMessage.Stream(oneOf(node, "stream", "stdout", "stderr"), text(node, "text"))
            );
            case "result" -> new Output(cell(node), result(node));
            case "error" -> new Output(cell(node), error(node));
            case "done" -> new Done(cell(node), oneOf(node, "status", "ok", "error"));
            default -> throw new ProtocolViolation("The sandbox sent a message of an unknown type.");
        };
    }

    private static Ready ready(JsonNode node) throws ProtocolViolation {
        JsonNode kernels = node.get("kernels");
        JsonNode kernel = node.get("kernel");
        if (kernel != null && kernel.isTextual() && kernels == null) {
            return new Ready(Set.of(), kernel.asText());
        }
        if (kernels != null && kernels.isArray() && kernel == null) {
            Set<String> ids = new HashSet<>();
            for (JsonNode id : kernels) {
                if (!id.isTextual()) {
                    throw new ProtocolViolation("The sandbox sent a malformed ready message.");
                }
                ids.add(id.asText());
            }
            return new Ready(ids, null);
        }
        throw new ProtocolViolation("The sandbox sent a malformed ready message.");
    }

    private static SandboxMessage result(JsonNode node) throws ProtocolViolation {
        String mime = text(node, "mime");
        if (!node.has("body")) {
            throw new ProtocolViolation("The sandbox sent a result with no body.");
        }
        if (!ALLOWED_MIMES.contains(mime)) {
            return new SandboxMessage.Unknown("result:" + mime);
        }
        JsonNode description = node.get("description");
        return new SandboxMessage.Result(mime, node.get("body"), description == null || description.isNull() ? null : description);
    }

    private static SandboxMessage error(JsonNode node) throws ProtocolViolation {
        List<String> traceback = new ArrayList<>();
        JsonNode lines = node.get("traceback");
        if (lines != null && !lines.isNull()) {
            if (!lines.isArray()) {
                throw new ProtocolViolation("The sandbox sent a malformed error message.");
            }
            for (JsonNode traceLine : lines) {
                if (!traceLine.isTextual()) {
                    throw new ProtocolViolation("The sandbox sent a malformed error message.");
                }
                traceback.add(traceLine.asText());
            }
        }
        return new SandboxMessage.Error(text(node, "ename"), text(node, "evalue"), traceback);
    }

    private static String cell(JsonNode node) throws ProtocolViolation {
        JsonNode cell = node.get("cell");
        if (cell != null && (cell.isTextual() || cell.isIntegralNumber())) {
            return cell.asText();
        }
        throw new ProtocolViolation("The sandbox sent a message with no cell.");
    }

    private static String text(JsonNode node, String field) throws ProtocolViolation {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new ProtocolViolation("The sandbox sent a message with a missing or malformed field.");
        }
        return value.asText();
    }

    private static String oneOf(JsonNode node, String field, String... allowed) throws ProtocolViolation {
        String value = text(node, field);
        for (String option : allowed) {
            if (option.equals(value)) {
                return value;
            }
        }
        throw new ProtocolViolation("The sandbox sent a message with a value that is not allowed.");
    }

    /** @return the line that runs {@code code} in the kernel; the code is a JSON string, so it cannot add or change a message */
    public static String exec(String kernel, String cell, String code) {
        ObjectNode node = JSON.createObjectNode().put("type", "exec").put("kernel", kernel).put("cell", cell).put("code", code);
        return node.toString();
    }

    public static String interrupt(String kernel, String cell) {
        return JSON.createObjectNode().put("type", "interrupt").put("kernel", kernel).put("cell", cell).toString();
    }

    public static String restart(String kernel) {
        return JSON.createObjectNode().put("type", "restart").put("kernel", kernel).toString();
    }

    /** @param kernel the kernel to stop, or null to stop every kernel and end the bridge */
    public static String shutdown(String kernel) {
        ObjectNode node = JSON.createObjectNode().put("type", "shutdown");
        if (kernel != null) {
            node.put("kernel", kernel);
        }
        return node.toString();
    }
}
