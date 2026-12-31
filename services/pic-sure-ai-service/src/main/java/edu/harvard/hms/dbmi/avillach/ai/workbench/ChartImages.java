package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The charts of one cell, as images a model could be asked about.
 *
 * @param pngs those that are valid PNGs within the size limit, in the order the cell drew them
 * @param unusable how many others there were
 */
public record ChartImages(List<byte[]> pngs, int unusable) {

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    public ChartImages {
        pngs = List.copyOf(pngs);
    }

    /** @param maxBytes the largest PNG, decoded */
    public static ChartImages of(UiView view, int maxBytes) {
        List<byte[]> pngs = new ArrayList<>();
        int unusable = 0;
        for (SandboxMessage message : view.messages()) {
            if (message instanceof SandboxMessage.Result result && ModelViewGate.PNG_MIME.equals(result.mime())) {
                byte[] png = decode(result.body(), maxBytes);
                if (png == null) {
                    unusable++;
                } else {
                    pngs.add(png);
                }
            }
        }
        return new ChartImages(pngs, unusable);
    }

    /** @return the PNG the sandbox sent as base64, or null when it is not one within the limit */
    static byte[] decode(JsonNode body, int maxBytes) {
        if (body == null || !body.isTextual() || body.textValue().length() > (long) maxBytes * 4 / 3 + 8) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(body.textValue());
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (bytes.length > maxBytes || bytes.length < PNG_SIGNATURE.length) {
            return null;
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (bytes[i] != PNG_SIGNATURE[i]) {
                return null;
            }
        }
        return bytes;
    }
}
