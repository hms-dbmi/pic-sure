package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.chat.CallerContext;
import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.LoadedFile;
import edu.harvard.hms.dbmi.avillach.commons.request.LogSanitizer;

/**
 * Gets a cohort's rows from the gateway's {@code /hpds/**} route under the caller's own token and streams them into the analysis session:
 * submit {@code POST /hpds/auth/query}, poll {@code GET .../{id}/status} until {@code AVAILABLE}, then stream {@code GET .../{id}/result}
 * (CSV) into {@link AnalysisWorkbench#loadData}. The gateway checks the token on every call, so what loads is bounded by what the user can
 * already export. The rows go from the response into the session and nowhere else: never into a log, a return value or the model's view.
 *
 * <p>The query service reads a whole result into memory, so the byte and row caps must sit below what its heap handles. Every cap and
 * timeout is a setting ({@code picsure.ai.workbench.load.*}), so the BDC readiness spike's findings change configuration, not code.
 *
 * <p>Rows are counted by scanning for line ends, without reading cell values. A value with a line break inside quotes counts as more than
 * one row, which can only make a load stop earlier than the row cap; the counts shown to the researcher come from the same scan.
 */
@Component
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class CohortLoader {

    private static final Logger log = LoggerFactory.getLogger(CohortLoader.class);

    private static final String QUERY_PATH = "/hpds/auth/query";
    /** The query id becomes a file name in the session volume, so it is checked rather than trusted. */
    private static final Pattern SAFE_QUERY_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final long MAX_POLL_INTERVAL_MILLIS = 10_000;
    /** Stands for "the last status call got no answer" where a 5xx would put its status code. */
    private static final int UNREACHABLE = -1;
    private static final Duration MIN_POLL_INTERVAL = Duration.ofMillis(10);

    /**
     * @param queryId the gateway's result id, or null for data that came without one
     * @param file the file's name in the session
     * @param columns the header's column names, in file order
     * @param rows the data rows, without the header
     */
    public record Loaded(String queryId, String file, List<String> columns, long rows) {
    }

    /** A load that did not finish; the message names the step and is safe to show the model. */
    public static final class CohortLoadException extends RuntimeException {

        public CohortLoadException(String message) {
            super(message);
        }
    }

    /**
     * @param maxRows the most data rows a cohort may hold
     * @param maxBytes the most bytes a cohort's CSV may hold
     * @param submitTimeout the longest the submit call may wait for an answer
     * @param pollTimeout the longest to wait for the query to become available, over all polls
     * @param pollInterval the wait before the first poll after a not-ready answer, 10 ms to 10 s; doubles up to ten seconds
     * @param fetchTimeout the longest the result call may wait without receiving data
     */
    public record Limits(
        long maxRows, long maxBytes, Duration submitTimeout, Duration pollTimeout, Duration pollInterval, Duration fetchTimeout
    ) {

        public Limits {
            if (maxRows < 1 || maxBytes < 1) {
                throw new IllegalArgumentException("picsure.ai.workbench.load max-rows and max-bytes must be at least 1");
            }
            for (Duration duration : List.of(submitTimeout, pollTimeout, pollInterval, fetchTimeout)) {
                if (duration.isZero() || duration.isNegative()) {
                    throw new IllegalArgumentException("picsure.ai.workbench.load timeouts must be positive, was " + duration);
                }
            }
            if (pollInterval.compareTo(MIN_POLL_INTERVAL) < 0 || pollInterval.toMillis() > MAX_POLL_INTERVAL_MILLIS) {
                throw new IllegalArgumentException(
                    "picsure.ai.workbench.load.poll-interval must be between 10ms and 10s (the wait doubles up to 10s), was " + pollInterval
                );
            }
        }
    }

    private final RestClient submitClient;
    private final RestClient fetchClient;
    private final String gatewayUrl;
    private final Duration connectTimeout;
    private final Limits limits;
    private final WorkbenchAudit audit;

    @Autowired
    public CohortLoader(
        @Value("${picsure.ai.mcp.gateway-url:}") String gatewayUrl, @Value("${picsure.ai.mcp.connect-timeout:5s}") Duration connectTimeout,
        @Value("${picsure.ai.workbench.load.max-rows:1000000}") long maxRows,
        @Value("${picsure.ai.workbench.load.max-bytes:67108864}") long maxBytes,
        @Value("${picsure.ai.workbench.load.submit-timeout:20s}") Duration submitTimeout,
        @Value("${picsure.ai.workbench.load.poll-timeout:120s}") Duration pollTimeout,
        @Value("${picsure.ai.workbench.load.poll-interval:2s}") Duration pollInterval,
        @Value("${picsure.ai.workbench.load.fetch-timeout:60s}") Duration fetchTimeout, WorkbenchAudit audit
    ) {
        this(gatewayUrl, connectTimeout, new Limits(maxRows, maxBytes, submitTimeout, pollTimeout, pollInterval, fetchTimeout), audit);
    }

    public CohortLoader(String gatewayUrl, Duration connectTimeout, Limits limits, WorkbenchAudit audit) {
        this.audit = audit;
        if (gatewayUrl == null || gatewayUrl.isBlank()) {
            throw new IllegalStateException("picsure.ai.mcp.gateway-url is required when the workbench is on");
        }
        this.limits = limits;
        this.gatewayUrl = gatewayUrl;
        this.connectTimeout = connectTimeout;
        this.submitClient = client(gatewayUrl, connectTimeout, limits.submitTimeout());
        // The status client is built per call (see awaitAvailable), so no call can run past the poll deadline.
        this.fetchClient = client(gatewayUrl, connectTimeout, limits.fetchTimeout());
    }

    static RestClient client(String gatewayUrl, Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl(gatewayUrl).requestFactory(factory).build();
    }

    /**
     * Loads one cohort into the owner's session.
     *
     * @param caller the researcher; their token goes on every gateway call
     * @param owner the session's owner
     * @param query the query request body, {@code {"query": {..., "expectedResultType": "DATAFRAME"}}}
     * @param workbench where the CSV goes
     * @return what was loaded, from the file's header and line count
     * @throws CohortLoadException when a step fails, times out or passes a cap; the message names the step. The cohort is not loaded then,
     *         and what the session already held is untouched ({@link AnalysisWorkbench#loadData} never replaces a file)
     */
    public Loaded load(CallerContext caller, String owner, JsonNode query, AnalysisWorkbench workbench) {
        List<String> conceptPaths = new ArrayList<>();
        query.path("query").path("select").forEach(path -> conceptPaths.add(path.asText()));
        String queryId = null;
        Loaded loaded = null;
        try {
            queryId = submit(caller, query);
            awaitAvailable(caller, queryId);
            loaded = fetch(caller, owner, queryId, fileFor(query), workbench);
            return loaded;
        } finally {
            if (loaded == null) {
                audit.cohortLoadFailed(owner, queryId, conceptPaths);
            } else {
                audit.cohortLoaded(owner, queryId, conceptPaths, loaded.rows(), loaded.columns().size());
            }
        }
    }

    /**
     * The file a query's cohort is saved as: named for the query itself, so asking for the same query again finds it rather than loading a
     * second copy. The gateway's result id is new on every submit, so it cannot name the file. The name is short because the model has to
     * copy it into its code, and it dropped characters from a 32-character one. Eight still keep the few files of one session apart.
     */
    public static String fileFor(JsonNode query) {
        return fileFor("cohort-", query);
    }

    static String fileFor(String prefix, JsonNode query) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(query.toString().getBytes(StandardCharsets.UTF_8));
            return prefix + HexFormat.of().formatHex(digest, 0, 4) + ".csv";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Makes this query's cohort the session's active data if it is already loaded, and calls no gateway.
     *
     * @return the file's column names and row count, or empty when this query has not been loaded in the session
     */
    public Optional<LoadedFile> useLoaded(String owner, JsonNode query, AnalysisWorkbench workbench) {
        return workbench.useData(owner, fileFor(query));
    }

    private String submit(CallerContext caller, JsonNode query) {
        JsonNode response = step(
            "submit",
            () -> submitClient.post().uri(QUERY_PATH).contentType(MediaType.APPLICATION_JSON).headers(caller::applyTo).body(query)
                .retrieve().body(JsonNode.class)
        );
        String id = response == null ? "" : response.path("picsureResultId").asText("");
        if (!SAFE_QUERY_ID.matcher(id).matches()) {
            throw new CohortLoadException(
                "Loading the cohort failed at the submit step: the query service did not return a usable query id."
            );
        }
        return id;
    }

    private void awaitAvailable(CallerContext caller, String queryId) {
        long deadline = System.nanoTime() + limits.pollTimeout().toNanos();
        long waitMillis = limits.pollInterval().toMillis();
        int[] serverError = new int[1];
        while (true) {
            if (deadline - System.nanoTime() <= 0) {
                throw pollExpired(serverError[0]);
            }
            // A call may not outlast what is left of the poll timeout, or the wait could run to the timeout plus one call.
            Duration callTimeout =
                Duration.ofNanos(Math.max(1_000_000, Math.min(limits.submitTimeout().toNanos(), deadline - System.nanoTime())));
            RestClient pollClient =
                client(gatewayUrl, callTimeout.compareTo(connectTimeout) < 0 ? callTimeout : connectTimeout, callTimeout);
            JsonNode response;
            try {
                response = step("poll", () -> {
                    try {
                        return pollClient.get().uri(QUERY_PATH + "/{id}/status", queryId).headers(caller::applyTo).retrieve()
                            .body(JsonNode.class);
                    } catch (HttpServerErrorException e) {
                        // A gateway or query-service blip: ask again until the deadline rather than lose a query that is still running.
                        serverError[0] = e.getStatusCode().value();
                        log.warn("Cohort load: poll answered {}, will retry", serverError[0]);
                        return null;
                    } catch (ResourceAccessException e) {
                        // A reset or a slow answer is the same kind of blip. A call cut short by the deadline ends the wait at the loop
                        // top, as a timeout.
                        if (!causedByTimeout(e)) {
                            serverError[0] = UNREACHABLE;
                        }
                        log.warn(
                            "Cohort load: poll could not reach the query service, will retry: {}", LogSanitizer.clean(ErrorSummary.of(e))
                        );
                        return null;
                    }
                });
            } catch (CohortLoadException e) {
                // The last call ran out of time after the service had been answering 5xx: that is the story, not the timeout.
                if (serverError[0] != 0 && deadline - System.nanoTime() <= 0) {
                    throw pollExpired(serverError[0]);
                }
                throw e;
            }
            if (response != null) {
                serverError[0] = 0;
            }
            String status = response == null ? "" : response.path("status").asText("");
            if ("AVAILABLE".equals(status)) {
                long size = response.path("sizeInBytes").asLong(0);
                if (size > limits.maxBytes()) {
                    throw new CohortLoadException(overByteCap(limits.maxBytes()));
                }
                return;
            }
            if ("ERROR".equals(status)) {
                throw new CohortLoadException("Loading the cohort failed at the poll step: the query service reported the query failed.");
            }
            long remaining = deadline - System.nanoTime();
            try {
                Thread.sleep(Math.max(1, Math.min(waitMillis, remaining / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CohortLoadException("Loading the cohort was cancelled at the poll step.");
            }
            waitMillis = Math.min(waitMillis * 2, MAX_POLL_INTERVAL_MILLIS);
        }
    }

    private CohortLoadException pollExpired(int serverError) {
        if (serverError == UNREACHABLE) {
            return new CohortLoadException(
                "Loading the cohort failed at the poll step: the query service could not be reached, and kept not answering until the "
                    + limits.pollTimeout().toSeconds() + "-second wait ended."
            );
        }
        if (serverError != 0) {
            return new CohortLoadException(
                "Loading the cohort failed at the poll step: the query service kept answering " + serverError + "."
            );
        }
        return new CohortLoadException(
            "Loading the cohort timed out at the poll step: the query did not finish in " + limits.pollTimeout().toSeconds()
                + " seconds. Tell the researcher, or load a smaller cohort."
        );
    }

    private Loaded fetch(CallerContext caller, String owner, String queryId, String file, AnalysisWorkbench workbench) {
        return step(
            "fetch",
            () -> fetchClient.get().uri(QUERY_PATH + "/{id}/result", queryId).headers(caller::applyTo).exchange((request, response) -> {
                HttpStatusCode status = response.getStatusCode();
                if (status.is4xxClientError() || status.is5xxServerError()) {
                    throw new HttpClientErrorException(status);
                }
                CountedCsv csv = new CountedCsv(response.getBody(), limits.maxBytes(), limits.maxRows());
                List<String> columns;
                try {
                    columns = workbench.loadData(owner, file, csv);
                    workbench.setRowCount(owner, file, csv.rows());
                } catch (RuntimeException e) {
                    // The cap, a cancel and a failed read surface from inside the stream, where the workbench wraps or replaces them:
                    // report the real cause.
                    if (csv.stopped() != null) {
                        throw new CohortLoadException(csv.stopped());
                    }
                    if (csv.readFailure() != null) {
                        log.warn("Cohort load failed: step=fetch error={}", LogSanitizer.clean(ErrorSummary.of(csv.readFailure())));
                        throw new CohortLoadException(
                            causedByTimeout(csv.readFailure())
                                ? "Loading the cohort timed out at the fetch step: the query service stopped sending the result. "
                                    + "Nothing was loaded. Tell the researcher, or load a smaller cohort."
                                : "Loading the cohort failed at the fetch step: the connection to the query service was lost. Nothing was loaded."
                        );
                    }
                    throw e;
                }
                return new Loaded(queryId, file, List.copyOf(columns), csv.rows());
            })
        );
    }

    /** Runs one gateway call, turning a failure into an error that names the step and never carries a URL or the gateway's own text. */
    private <T> T step(String name, java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (CohortLoadException e) {
            throw e;
        } catch (HttpStatusCodeException e) {
            int code = e.getStatusCode().value();
            if (code == 401) {
                throw new CohortLoadException(
                    "The researcher's login is no longer valid, so nothing was loaded. Tell them to log in again and ask once more."
                );
            }
            if (code == 403) {
                throw new CohortLoadException(
                    "Access denied: the researcher's account may not load this data, so nothing was loaded. Tell them in plain words."
                );
            }
            log.warn("Cohort load failed: step={} status={}", name, code);
            throw new CohortLoadException("Loading the cohort failed at the " + name + " step: the query service answered " + code + ".");
        } catch (ResourceAccessException e) {
            log.warn("Cohort load failed: step={} error={}", name, LogSanitizer.clean(ErrorSummary.of(e)));
            if (causedByTimeout(e)) {
                throw new CohortLoadException(
                    "Loading the cohort timed out at the " + name + " step. Tell the researcher, or load a smaller cohort."
                );
            }
            throw new CohortLoadException("Loading the cohort failed at the " + name + " step: the query service could not be reached.");
        } catch (RestClientException e) {
            log.warn("Cohort load failed: step={} error={}", name, LogSanitizer.clean(ErrorSummary.of(e)));
            // A read that times out while the body is being read is not a ResourceAccessException, but its cause is still the timeout.
            if (causedByTimeout(e)) {
                throw new CohortLoadException(
                    "Loading the cohort timed out at the " + name + " step. Tell the researcher, or load a smaller cohort."
                );
            }
            throw new CohortLoadException("Loading the cohort failed at the " + name + " step.");
        }
    }

    private static String overByteCap(long maxBytes) {
        return "Loading the cohort stopped at the fetch step: the cohort is larger than the " + maxBytes
            + "-byte limit, so nothing was loaded. Ask the researcher to narrow the query or select fewer variables.";
    }

    /** The JDK wraps a read timeout, so look down the whole cause chain rather than only at the first cause. */
    static boolean causedByTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Counts bytes and line ends as the CSV passes and stops it past a cap or when the thread is interrupted, without ever reading a cell's
     * value. Every byte is passed on unchanged.
     */
    public static final class CountedCsv extends FilterInputStream {

        private final long maxBytes;
        private final long maxRows;
        private long bytes;
        private long lineEnds;
        private int last = -1;
        private String stopped;
        private IOException readFailure;

        public CountedCsv(InputStream in, long maxBytes, long maxRows) {
            super(in);
            this.maxBytes = maxBytes;
            this.maxRows = maxRows;
        }

        /** @return why the stream stopped the load (cap or cancel), or null */
        public String stopped() {
            return stopped;
        }

        /** @return the data rows seen: the lines after the header, counting an unterminated last line */
        public long rows() {
            long lines = lineEnds + (last != -1 && last != '\n' ? 1 : 0);
            return Math.max(0, lines - 1);
        }

        /** @return the error the response body itself threw (a stall past the read timeout, a lost connection), or null */
        public IOException readFailure() {
            return readFailure;
        }

        @Override
        public int read() throws IOException {
            checkInterrupt();
            int value;
            try {
                value = super.read();
            } catch (IOException e) {
                readFailure = e;
                throw e;
            }
            if (value != -1) {
                count(new byte[] {(byte) value}, 0, 1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            checkInterrupt();
            int read;
            try {
                read = super.read(buffer, offset, length);
            } catch (IOException e) {
                readFailure = e;
                throw e;
            }
            if (read > 0) {
                count(buffer, offset, read);
            }
            return read;
        }

        private void checkInterrupt() throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                stopped = "Loading the cohort was cancelled at the fetch step. Nothing was loaded.";
                throw new InterruptedIOException("cohort load cancelled");
            }
        }

        private void count(byte[] buffer, int offset, int length) throws IOException {
            bytes += length;
            for (int i = offset; i < offset + length; i++) {
                if (buffer[i] == '\n') {
                    lineEnds++;
                }
            }
            last = buffer[offset + length - 1];
            if (bytes > maxBytes) {
                stopped = overByteCap(maxBytes);
                throw new IOException("cohort over the byte cap");
            }
            // rows() counts a last line that has no line end yet, so a final unterminated row cannot slip past the cap.
            if (rows() > maxRows) {
                stopped = "Loading the cohort stopped at the fetch step: the cohort has more than " + maxRows
                    + " rows, so nothing was loaded. Ask the researcher to narrow the query.";
                throw new IOException("cohort over the row cap");
            }
        }
    }
}
