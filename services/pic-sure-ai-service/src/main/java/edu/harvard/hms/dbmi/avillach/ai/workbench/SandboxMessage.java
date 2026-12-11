package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One typed message a sandbox sent for a cell, after the runner has parsed and checked the line (see the sandbox image's protocol). The
 * gate ({@link ModelViewGate}) works from these and never from raw stdout. The bridge is untrusted, so every field here is too.
 */
public sealed interface SandboxMessage {

    /**
     * @param stream {@code stdout} or {@code stderr}
     * @param text the text written
     */
    record Stream(String stream, String text) implements SandboxMessage {
    }

    /**
     * @param mime the type of the result: {@code application/vnd.picsure.table+json}, {@code image/png} or {@code text/plain}
     * @param body the result: a table object, a base64 PNG string, or text
     * @param description for a figure, the title and axis labels read from the figure object; null otherwise
     */
    record Result(String mime, JsonNode body, JsonNode description) implements SandboxMessage {
    }

    /**
     * @param ename the exception type
     * @param evalue the exception message
     * @param traceback the traceback lines, which may carry terminal colour codes
     */
    record Error(String ename, String evalue, List<String> traceback) implements SandboxMessage {

        public Error {
            traceback = traceback == null ? List.of() : traceback.stream().filter(Objects::nonNull).toList();
        }
    }

    /**
     * A message of a type the runner could not classify. The gate withholds it and says so.
     *
     * @param type the type name the sandbox claimed
     */
    record Unknown(String type) implements SandboxMessage {
    }
}
