package edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary;

import com.google.common.collect.Lists;
import edu.harvard.dbmi.avillach.logging.HttpUrls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Fetches concept details from the dictionary service's internal export metadata endpoint for exports that write a data dictionary table.
 * Every call carries the shared internal token and names HPDS as its caller. The bean always exists. A deployment that sets no
 * {@code dictionary.url} or no {@code picsure.internal.token} gets a {@link DictionaryUnavailableException} when an export asks for
 * concepts. A dictionary that is not configured to export a metadata key this service asks for, today only {@code drs_uri}, is not a
 * failure: it still answers with every other concept detail, and the export is written without that metadata for some or all concepts.
 */
@Service
public class DictionaryService {

    private static final Logger log = LoggerFactory.getLogger(DictionaryService.class);
    private static final String URL_PROPERTY = "dictionary.url";
    private static final String TOKEN_PROPERTY = "picsure.internal.token";
    private static final String TOKEN_ENVIRONMENT_VARIABLE = "PICSURE_INTERNAL_TOKEN";
    private static final String EXPORT_METADATA_PATH = "/internal/concepts/export-metadata";
    private static final String DRS_URI_META_KEY = "drs_uri";
    private static final List<String> EXPORT_META_KEYS = List.of(DRS_URI_META_KEY);
    private static final String DICTIONARY_EXPORT_KEYS_PROPERTY = "metadata.internal_export_keys";

    /**
     * Largest number of concept paths the dictionary accepts in one export metadata request. Must match
     * {@code ConceptService.MAX_EXPORT_CONCEPT_PATHS} in the dictionary service, which this module does not depend on.
     */
    static final int MAX_BATCH_SIZE = 5000;

    /**
     * Number of concept paths sent in one request when {@code dictionary.batch-size} is not set. It equals {@link #MAX_BATCH_SIZE}, so an
     * export of up to that many columns makes a single request.
     */
    static final int DEFAULT_BATCH_SIZE = MAX_BATCH_SIZE;

    /**
     * Header that carries the shared internal token. The value equals {@code InternalTokenFilter.HEADER} in pic-sure-spring-commons, which
     * this module does not depend on.
     */
    static final String INTERNAL_TOKEN_HEADER = "X-PIC-SURE-INTERNAL-TOKEN";

    /**
     * Header the dictionary's audit filter records as the {@code caller} of a request. No module this one depends on declares the name.
     */
    static final String CLIENT_TYPE_HEADER = "X-Client-Type";

    /**
     * Client type that names HPDS as the caller, so the dictionary's audit events tell these calls apart from an end-user client's. It
     * matches the client type HPDS uses for its own audit events.
     */
    static final String CLIENT_TYPE_HPDS = "hpds";

    private final String dictionaryUrl;
    private final String internalToken;
    private final int batchSize;
    private final RestTemplate restTemplate;
    private final List<String> exportMetaKeys;

    /**
     * Creates the service with an HTTP client that applies the given timeouts.
     *
     * @param dictionaryUrl base URL of the dictionary service root, blank when the deployment has none
     * @param internalToken shared secret the dictionary requires on its internal endpoints, blank when the deployment has none
     * @param connectTimeoutMs milliseconds to wait for a connection to the dictionary
     * @param readTimeoutMs milliseconds to wait for the dictionary to answer one batch
     * @param batchSize largest number of concept paths sent in one request
     * @throws IllegalArgumentException if {@code batchSize} is below one or above {@value #MAX_BATCH_SIZE}
     */
    @Autowired
    public DictionaryService(
        @Value("${dictionary.url:}") String dictionaryUrl, @Value("${picsure.internal.token:}") String internalToken,
        @Value("${dictionary.connect-timeout-ms:5000}") int connectTimeoutMs,
        @Value("${dictionary.read-timeout-ms:30000}") int readTimeoutMs,
        @Value("${dictionary.batch-size:" + DEFAULT_BATCH_SIZE + "}") int batchSize
    ) {
        this(dictionaryUrl, internalToken, batchSize, restTemplateWithTimeouts(connectTimeoutMs, readTimeoutMs));
    }

    /**
     * Creates the service around a supplied HTTP client, asking the dictionary for the metadata keys an export writes.
     *
     * @param dictionaryUrl base URL of the dictionary service root, blank when the deployment has none
     * @param internalToken shared secret the dictionary requires on its internal endpoints, blank when the deployment has none
     * @param batchSize largest number of concept paths sent in one request
     * @param restTemplate client used for every dictionary call
     * @throws IllegalArgumentException if {@code batchSize} is below one or above {@value #MAX_BATCH_SIZE}
     */
    DictionaryService(String dictionaryUrl, String internalToken, int batchSize, RestTemplate restTemplate) {
        this(dictionaryUrl, internalToken, batchSize, restTemplate, EXPORT_META_KEYS);
    }

    /**
     * Creates the service around a supplied HTTP client and a supplied set of metadata keys.
     *
     * @param dictionaryUrl base URL of the dictionary service root, blank when the deployment has none
     * @param internalToken shared secret the dictionary requires on its internal endpoints, blank when the deployment has none
     * @param batchSize largest number of concept paths sent in one request
     * @param restTemplate client used for every dictionary call
     * @param exportMetaKeys the raw metadata keys requested for every concept
     * @throws IllegalArgumentException if {@code batchSize} is below one or above {@value #MAX_BATCH_SIZE}
     */
    DictionaryService(String dictionaryUrl, String internalToken, int batchSize, RestTemplate restTemplate, List<String> exportMetaKeys) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("dictionary.batch-size must be at least 1 but was " + batchSize);
        }
        if (batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("dictionary.batch-size must be at most " + MAX_BATCH_SIZE + " but was " + batchSize);
        }
        this.dictionaryUrl = dictionaryUrl == null ? "" : dictionaryUrl.strip().replaceAll("/+$", "");
        this.internalToken = internalToken == null ? "" : internalToken.strip();
        this.batchSize = batchSize;
        this.restTemplate = restTemplate;
        this.exportMetaKeys = List.copyOf(exportMetaKeys);
    }

    private static RestTemplate restTemplateWithTimeouts(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return new RestTemplate(requestFactory);
    }

    /**
     * Fetches the details of the given concept paths, one request per batch, in the order the dictionary returns them. A path the
     * dictionary does not know is left out of the result. Each concept's {@code meta} holds only the metadata keys this service asks for,
     * today only {@code drs_uri}, under the raw key, when the dictionary has a value for it.
     *
     * <p>A dictionary whose {@code metadata.internal_export_keys} does not list a requested key answers with every other detail and names
     * the key as unserved. That is not a failure: the concepts of that answer are returned without the key in their {@code meta}, and one
     * warning that names every requested key reported unserved is logged for the call, however many batches it took. Batches are answered
     * one at a time, so when they disagree the concepts of a batch that served the key keep it. A key the dictionary reports unserved that
     * this service did not ask for is ignored and never logged.
     *
     * @param conceptPaths the concept paths to look up
     * @return the concepts the dictionary returned across all batches
     * @throws DictionaryUnavailableException if the configured dictionary URL is blank or not an absolute http or https URL, the internal
     *         token is blank, the dictionary rejects the token or the request, a request fails, or a response has no body or a body without
     *         its concepts or its unserved metadata keys
     */
    public List<Concept> getConcepts(List<String> conceptPaths) {
        String exportMetadataUrl = requireAbsoluteHttpUrl() + EXPORT_METADATA_PATH;
        HttpHeaders headers = new HttpHeaders();
        headers.set(INTERNAL_TOKEN_HEADER, requireInternalToken());
        headers.set(CLIENT_TYPE_HEADER, CLIENT_TYPE_HPDS);
        List<Concept> concepts = new ArrayList<>();
        Set<String> reportedUnservedMetaKeys = new HashSet<>();
        for (List<String> batch : Lists.partition(conceptPaths, batchSize)) {
            ConceptExportResponse response =
                fetchBatch(exportMetadataUrl, new HttpEntity<>(new ConceptExportRequest(batch, exportMetaKeys), headers));
            concepts.addAll(response.concepts());
            reportedUnservedMetaKeys.addAll(response.unservedMetaKeys());
        }
        List<String> unservedExportMetaKeys = exportMetaKeys.stream().filter(reportedUnservedMetaKeys::contains).toList();
        if (!unservedExportMetaKeys.isEmpty()) {
            String unservedKeyNames = String.join(", ", unservedExportMetaKeys);
            log.warn(
                "The dictionary is not configured to export {}, so this export is written without that metadata for some or all "
                    + "concepts. Add {} to the dictionary property {} to export it.",
                unservedKeyNames, unservedKeyNames, DICTIONARY_EXPORT_KEYS_PROPERTY
            );
        }
        return concepts;
    }

    private String requireInternalToken() {
        if (internalToken.isEmpty()) {
            throw new DictionaryUnavailableException(
                "No internal token is configured for dictionary calls, set " + TOKEN_PROPERTY + " (" + TOKEN_ENVIRONMENT_VARIABLE + ")"
            );
        }
        return internalToken;
    }

    private String requireAbsoluteHttpUrl() {
        if (dictionaryUrl.isEmpty()) {
            throw new DictionaryUnavailableException("No dictionary URL is configured, set " + URL_PROPERTY);
        }
        try {
            HttpUrls.requireAbsoluteHttpUrl(URL_PROPERTY, dictionaryUrl);
        } catch (IllegalArgumentException e) {
            throw new DictionaryUnavailableException(e.getMessage(), e);
        }
        return dictionaryUrl;
    }

    private ConceptExportResponse fetchBatch(String exportMetadataUrl, HttpEntity<ConceptExportRequest> request) {
        ConceptExportResponse body;
        try {
            body = restTemplate.exchange(exportMetadataUrl, HttpMethod.POST, request, ConceptExportResponse.class).getBody();
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw new DictionaryUnavailableException(
                "Dictionary request to " + exportMetadataUrl + " was rejected with " + e.getStatusCode().value() + ", check that "
                    + TOKEN_PROPERTY + " (" + TOKEN_ENVIRONMENT_VARIABLE + ") matches the token the dictionary is configured with",
                e
            );
        } catch (HttpClientErrorException e) {
            throw new DictionaryUnavailableException(
                "The dictionary rejected the request to " + exportMetadataUrl + " with status " + e.getStatusCode().value(), e
            );
        } catch (RestClientException e) {
            throw new DictionaryUnavailableException("Dictionary request to " + exportMetadataUrl + " failed", e);
        }
        if (body == null) {
            throw new DictionaryUnavailableException("Dictionary request to " + exportMetadataUrl + " returned no body");
        }
        if (body.concepts() == null || body.unservedMetaKeys() == null) {
            throw new DictionaryUnavailableException(
                "Dictionary request to " + exportMetadataUrl + " returned a body without its concepts or its unservedMetaKeys"
            );
        }
        return body;
    }
}
