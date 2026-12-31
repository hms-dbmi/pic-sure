package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.chat.CallerContext;
import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.CohortLoader.CohortLoadException;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.CohortLoader.Loaded;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.LoadedFile;
import edu.harvard.hms.dbmi.avillach.commons.request.LogSanitizer;

/**
 * Gets the variants a cohort carries in some genes, as the researcher, and streams them into the analysis session as one row per patient
 * per variant ({@link VcfRows}). HPDS answers {@code VCF_EXCERPT} only synchronously, and it and the query service each build the whole
 * answer in memory first, so the variants are counted before they are asked for and too many are never asked for.
 *
 * <p>As with {@link CohortLoader}, the rows go from the response into the session and nowhere else.
 */
@Component
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class VariantLoader {

    private static final Logger log = LoggerFactory.getLogger(VariantLoader.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String QUERY_SYNC_PATH = "/hpds/auth/query/sync";
    private static final String NO_VARIANTS = "No Variants Found";
    private static final String NOT_ALLOWED = "VCF_EXCERPT query type not allowed";
    /** The longest count answer or error answer worth reading. */
    private static final int MAX_SHORT_ANSWER_BYTES = 65_536;
    private static final Duration MAX_COUNT_TIMEOUT = Duration.ofSeconds(60);

    /**
     * @param maxVariants the most variants one load may ask for
     * @param maxRows the most rows the reshaped file may hold
     * @param maxBytes the most bytes the reshaped file may hold
     * @param timeout the longest to wait for the variants without receiving data
     */
    public record Limits(long maxVariants, long maxRows, long maxBytes, Duration timeout) {

        public Limits {
            if (maxVariants < 1 || maxRows < 1 || maxBytes < 1) {
                throw new IllegalArgumentException("picsure.ai.workbench.load max-variants, max-rows and max-bytes must be at least 1");
            }
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("picsure.ai.workbench.load.variants-timeout must be positive, was " + timeout);
            }
        }
    }

    private final RestClient countClient;
    private final RestClient excerptClient;
    private final Limits limits;
    private final WorkbenchAudit audit;

    @Autowired
    public VariantLoader(
        @Value("${picsure.ai.mcp.gateway-url:}") String gatewayUrl, @Value("${picsure.ai.mcp.connect-timeout:5s}") Duration connectTimeout,
        @Value("${picsure.ai.workbench.load.max-variants:10000}") long maxVariants,
        @Value("${picsure.ai.workbench.load.max-rows:1000000}") long maxRows,
        @Value("${picsure.ai.workbench.load.max-bytes:67108864}") long maxBytes,
        @Value("${picsure.ai.workbench.load.variants-timeout:180s}") Duration timeout, WorkbenchAudit audit
    ) {
        this(gatewayUrl, connectTimeout, new Limits(maxVariants, maxRows, maxBytes, timeout), audit);
    }

    public VariantLoader(String gatewayUrl, Duration connectTimeout, Limits limits, WorkbenchAudit audit) {
        if (gatewayUrl == null || gatewayUrl.isBlank()) {
            throw new IllegalStateException("picsure.ai.mcp.gateway-url is required when the workbench is on");
        }
        this.limits = limits;
        this.audit = audit;
        Duration countTimeout = limits.timeout().compareTo(MAX_COUNT_TIMEOUT) < 0 ? limits.timeout() : MAX_COUNT_TIMEOUT;
        this.countClient = CohortLoader.client(gatewayUrl, connectTimeout, countTimeout);
        this.excerptClient = CohortLoader.client(gatewayUrl, connectTimeout, limits.timeout());
    }

    /** @return the file a query's variants are saved as, named for the query as {@link CohortLoader#fileFor} does */
    public static String fileFor(JsonNode query) {
        return CohortLoader.fileFor("variants-", query);
    }

    /** Makes this query's variants the session's active data if they are already loaded, and calls no gateway. */
    public Optional<LoadedFile> useLoaded(String owner, JsonNode query, AnalysisWorkbench workbench) {
        return workbench.useData(owner, fileFor(query));
    }

    /**
     * Counts the variants and, if there are any and not too many, loads them.
     *
     * @param caller the researcher; their token goes on both calls
     * @param owner the session's owner
     * @param genes the genes asked for, for the audit event
     * @param query the query request body, {@code {"query": {..., "expectedResultType": "VCF_EXCERPT"}}}
     * @param workbench where the CSV goes
     * @return what was loaded, or empty when the cohort carries no matching variant
     * @throws CohortLoadException when nothing was loaded; the message is safe to show the model
     */
    public Optional<Loaded> load(CallerContext caller, String owner, List<String> genes, JsonNode query, AnalysisWorkbench workbench) {
        Optional<Loaded> loaded = null;
        try {
            long variants = count(caller, query);
            if (variants > limits.maxVariants()) {
                throw new CohortLoadException(
                    "Nothing was loaded: " + variants + " variants match, over the limit of " + limits.maxVariants()
                        + ". Ask for fewer genes, or narrow by severity or frequency, and tell the researcher both numbers."
                );
            }
            loaded = variants == 0 ? Optional.empty() : fetch(caller, owner, query, workbench);
            return loaded;
        } finally {
            if (loaded == null) {
                audit.variantsLoadFailed(owner, genes);
            } else {
                audit.variantsLoaded(
                    owner, genes, loaded.map(Loaded::rows).orElse(0L), loaded.map(result -> result.columns().size()).orElse(0)
                );
            }
        }
    }

    private long count(CallerContext caller, JsonNode query) {
        JsonNode countQuery = query.deepCopy();
        ((ObjectNode) countQuery.path("query")).put("expectedResultType", "VARIANT_COUNT_FOR_QUERY");
        return ask(countClient, caller, countQuery, response -> {
            JsonNode count = JSON.readTree(response.getBody().readNBytes(MAX_SHORT_ANSWER_BYTES)).path("count");
            // HPDS sends the count as a number, or as text when it is zero.
            if (!count.isValueNode() || !count.asText().matches("\\d{1,18}")) {
                throw new CohortLoadException(
                    "Loading the variants failed: the data service did not say how many match. Nothing was loaded."
                );
            }
            return count.asLong();
        });
    }

    private Optional<Loaded> fetch(CallerContext caller, String owner, JsonNode query, AnalysisWorkbench workbench) {
        String file = fileFor(query);
        return ask(excerptClient, caller, query, response -> {
            VcfRows rows;
            try {
                rows = new VcfRows(response.getBody());
            } catch (VcfRows.NotATableException e) {
                String answer = e.firstLine().strip();
                if (NO_VARIANTS.equals(answer)) {
                    return Optional.empty();
                }
                throw new CohortLoadException(
                    NOT_ALLOWED.equals(answer)
                        ? "Loading variants is not available on this PIC-SURE: it is switched off there. Do not retry; tell the researcher."
                        : "Loading the variants failed: the data service did not return a table of variants. Nothing was loaded."
                );
            }
            CohortLoader.CountedCsv csv = new CohortLoader.CountedCsv(rows, limits.maxBytes(), limits.maxRows());
            try {
                List<String> columns = workbench.loadData(owner, file, csv);
                workbench.setRowCount(owner, file, csv.rows());
                return Optional.of(new Loaded(null, file, List.copyOf(columns), csv.rows()));
            } catch (RuntimeException e) {
                // A cap, a cancel or a failed read surfaces inside the stream, where the workbench wraps or replaces it.
                if (csv.stopped() != null) {
                    throw new CohortLoadException(
                        Thread.currentThread().isInterrupted() ? "Loading the variants was cancelled. Nothing was loaded."
                            : "Nothing was loaded: the variants are more than one file may hold (" + limits.maxRows() + " rows or "
                                + limits.maxBytes() + " bytes). Ask for fewer genes, or narrow by severity or frequency."
                    );
                }
                if (csv.readFailure() != null) {
                    throw failed(csv.readFailure());
                }
                throw e;
            }
        });
    }

    private interface Answer<T> {
        T read(ClientHttpResponse response) throws IOException;
    }

    /** Sends one query, turning a failure into an error that never carries a URL or the gateway's own text. */
    private static <T> T ask(RestClient client, CallerContext caller, JsonNode query, Answer<T> answer) {
        try {
            return client.post().uri(QUERY_SYNC_PATH).contentType(MediaType.APPLICATION_JSON).headers(caller::applyTo).body(query)
                .exchange((request, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw refused(response);
                    }
                    return answer.read(response);
                });
        } catch (RestClientException e) {
            throw failed(e);
        }
    }

    private static CohortLoadException refused(ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        log.warn("Variant load failed: status={}", status);
        return new CohortLoadException(switch (status) {
            case 401 -> "The researcher's login is no longer valid, so nothing was loaded. Tell them to log in again and ask once more.";
            case 403 -> consentDenied(response.getBody())
                ? "The researcher does not have access to genomic data for this cohort, so nothing was loaded. Do not retry; tell them."
                : "Access denied: the researcher's account may not load this data, so nothing was loaded. Tell them in plain words.";
            default -> "Loading the variants failed: the data service answered " + status + ". Nothing was loaded.";
        });
    }

    /** @return whether the query service refused because the researcher has no consent that covers genomic data */
    private static boolean consentDenied(InputStream body) {
        try (body) {
            return "consent_denied".equals(JSON.readTree(body.readNBytes(MAX_SHORT_ANSWER_BYTES)).path("errorType").asText());
        } catch (IOException e) {
            return false;
        }
    }

    private static CohortLoadException failed(Exception e) {
        log.warn("Variant load failed: {}", LogSanitizer.clean(ErrorSummary.of(e)));
        return new CohortLoadException(
            CohortLoader.causedByTimeout(e)
                ? "Loading the variants took too long, so nothing was loaded. Ask for fewer genes, or narrow by severity or frequency."
                : "Loading the variants failed: the connection to the data service was lost or its answer was cut short. Nothing was loaded."
        );
    }
}
