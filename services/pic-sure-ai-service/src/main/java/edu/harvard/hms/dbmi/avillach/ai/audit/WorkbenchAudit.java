package edu.harvard.hms.dbmi.avillach.ai.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.dbmi.avillach.logging.RequestInfo;

/**
 * Sends the analysis workbench's audit events to the logging service: who did what, with which data, and when (the service adds the time).
 *
 * <p>An event never holds code, an error message, a prompt, a model reply or a patient value. The methods take code only to hash it. An
 * event that cannot be sent is dropped with a warning and never fails the researcher's request.</p>
 */
public class WorkbenchAudit {

    private static final Logger log = LoggerFactory.getLogger(WorkbenchAudit.class);
    private static final String TYPE = "WORKBENCH";
    private static final String USER_OWNER = "user:";
    /** The browser chooses the chat request id, so only a plain id is recorded. */
    private static final Pattern PLAIN_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String OTHER = "other";
    /**
     * The exception types recorded by name. Code can define an exception named after a patient value, so any type not listed is recorded as
     * {@value #OTHER}.
     */
    private static final Set<String> KNOWN_EXCEPTIONS = Set.of(
        "ArithmeticError", "AssertionError", "AttributeError", "BrokenPipeError", "ConnectionError", "ConvergenceError", "EOFError",
        "EmptyDataError", "Exception", "FileExistsError", "FileNotFoundError", "FloatingPointError", "ImportError", "IndentationError",
        "IndexError", "IndexingError", "IsADirectoryError", "KeyError", "KeyboardInterrupt", "LinAlgError", "LookupError", "MemoryError",
        "MergeError", "ModuleNotFoundError", "NameError", "NotADirectoryError", "NotFittedError", "NotImplementedError", "OSError",
        "OverflowError", "ParserError", "PatsyError", "PerfectSeparationError", "PermissionError", "RecursionError", "RuntimeError",
        "StopIteration", "SyntaxError", "SystemExit", "TabError", "TimeoutError", "TypeError", "UnboundLocalError",
        "UndefinedVariableError", "UnicodeDecodeError", "UnicodeEncodeError", "UnicodeError", "ValueError", "ZeroDivisionError"
    );

    private final LoggingClient client;

    public WorkbenchAudit(LoggingClient client) {
        this.client = client;
    }

    /** @return an audit that sends nothing */
    public static WorkbenchAudit none() {
        return new WorkbenchAudit(LoggingClient.noOp());
    }

    /** A cohort's patient-level data was put in the owner's session. */
    public void cohortLoaded(String owner, String queryId, List<String> conceptPaths, long rows, int columns) {
        Map<String, Object> fields = cohort(owner, queryId, conceptPaths);
        fields.put("row_count", rows);
        fields.put("column_count", columns);
        fields.put("outcome", "success");
        send("workbench.cohort.load", fields);
    }

    /** @param queryId null when the query service gave none */
    public void cohortLoadFailed(String owner, String queryId, List<String> conceptPaths) {
        Map<String, Object> fields = cohort(owner, queryId, conceptPaths);
        fields.put("outcome", "failure");
        send("workbench.cohort.load", fields);
    }

    /** The variants a cohort carries in some genes were put in the owner's session; no rows when it carries none. */
    public void variantsLoaded(String owner, List<String> genes, long rows, int columns) {
        Map<String, Object> fields = user(owner);
        fields.put("genes", List.copyOf(genes));
        fields.put("row_count", rows);
        fields.put("column_count", columns);
        fields.put("outcome", "success");
        send("workbench.variants.load", fields);
    }

    /** Nothing was loaded, because a query failed or matched too many variants. */
    public void variantsLoadFailed(String owner, List<String> genes) {
        Map<String, Object> fields = user(owner);
        fields.put("genes", List.copyOf(genes));
        fields.put("outcome", "failure");
        send("workbench.variants.load", fields);
    }

    private static Map<String, Object> cohort(String owner, String queryId, List<String> conceptPaths) {
        Map<String, Object> fields = user(owner);
        if (queryId != null) {
            fields.put("query_id", queryId);
        }
        fields.put("concept_paths", List.copyOf(conceptPaths));
        return fields;
    }

    /**
     * One cell ran.
     *
     * @param status how it ended: a cell outcome, or {@code failed} when the sandbox failed under it
     * @param exceptionType the type of the error the cell raised, or null
     * @param replay true when a kept cell was run again to check a notebook, rather than by the model
     */
    public void cellRan(
        String owner, String sessionId, String cellId, String status, String exceptionType, String code, Duration duration,
        long outputBytes, boolean replay
    ) {
        Map<String, Object> fields = session(owner, sessionId);
        fields.put("cell_id", cellId);
        fields.put("status", status);
        if (exceptionType != null) {
            fields.put("exception_type", KNOWN_EXCEPTIONS.contains(exceptionType) ? exceptionType : OTHER);
        }
        fields.put("code_hash", hash(sessionId, code));
        fields.put("code_length", code.length());
        fields.put("duration_ms", duration.toMillis());
        fields.put("output_bytes", outputBytes);
        send(replay ? "workbench.cell.replay" : "workbench.cell.run", fields);
    }

    /** @param sessionId the owner's open session, or null when it has ended: the code outlives it */
    public void downloaded(String owner, String sessionId, String format) {
        Map<String, Object> fields = session(owner, sessionId);
        fields.put("format", format);
        send("workbench.code.download", fields);
    }

    public void paperUploaded(String owner, int pages, long bytes, String outcome) {
        Map<String, Object> fields = user(owner);
        fields.put("page_count", pages);
        fields.put("byte_size", bytes);
        fields.put("outcome", outcome);
        send("workbench.paper.upload", fields);
    }

    public void sessionOpened(String owner, String sessionId) {
        send("workbench.session.open", session(owner, sessionId));
    }

    public void sessionClosed(String owner, String sessionId, String reason) {
        Map<String, Object> fields = session(owner, sessionId);
        fields.put("reason", reason);
        send("workbench.session.close", fields);
    }

    private static Map<String, Object> user(String owner) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("user_id", owner.startsWith(USER_OWNER) ? owner.substring(USER_OWNER.length()) : owner);
        return fields;
    }

    private static Map<String, Object> session(String owner, String sessionId) {
        Map<String, Object> fields = user(owner);
        if (sessionId != null) {
            fields.put("workbench_session", sessionId);
        }
        return fields;
    }

    /**
     * SHA-256 of the session id, a newline and the code. The same code in two sessions gives two hashes, so hashes do not link researchers;
     * someone who holds the code can still check it against the event, which carries the session id.
     */
    private static String hash(String sessionId, String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((sessionId + "\n" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The request's own id, or the chat request's for a turn that runs after its request was answered. */
    private static String requestId() {
        String id = MDC.get("requestId");
        if (id == null) {
            id = MDC.get("chatRequestId");
        }
        return id != null && PLAIN_ID.matcher(id).matches() ? id : null;
    }

    private void send(String action, Map<String, Object> fields) {
        try {
            LoggingEvent.Builder event = LoggingEvent.builder(TYPE).action(action).metadata(fields);
            String requestId = requestId();
            if (requestId != null) {
                event.request(RequestInfo.builder().requestId(requestId).build());
            }
            // No bearer token: only the gateway clients may read it. The user is in the fields, as the gateway verified them.
            client.send(event.build(), null, null);
        } catch (RuntimeException e) {
            log.warn("Audit event {} was not sent: {}", action, e.getClass().getSimpleName());
        }
    }
}
