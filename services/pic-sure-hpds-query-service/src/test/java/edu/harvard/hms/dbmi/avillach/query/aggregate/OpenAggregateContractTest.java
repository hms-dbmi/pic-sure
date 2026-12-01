package edu.harvard.hms.dbmi.avillach.query.aggregate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import edu.harvard.dbmi.avillach.domain.ContinuousBinningResponse;
import edu.harvard.dbmi.avillach.domain.GeneralQueryRequest;
import edu.harvard.dbmi.avillach.domain.SaveQueryRequest;
import edu.harvard.dbmi.avillach.domain.StoredQuery;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureExceptionAdvice;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.query.error.GlobalExceptionHandler;
import edu.harvard.hms.dbmi.avillach.query.operations.OperationsClient;

/**
 * Pins the open aggregate path's responses and downstream calls. For each result type the open path serves, the frontend's exact request
 * body goes in, and the test checks the response body byte for byte, the order of the downstream calls, and each downstream body. The
 * pass-through rows were captured from the code before it read a typed {@link Query}; the obfuscated rows follow the ALS-11285 rules,
 * including the concept-metadata searches that set chart ranges and categorical values.
 *
 * <p>Search terms are compared byte for byte, and the binning request as JSON. A query sent to HPDS is compared as a value: both bodies are
 * read with a mapper that fails on unknown members, as HPDS reads them, and written back in record order. Byte equality cannot hold there
 * for a browser body, because the untyped path forwarded the browser's member order and omissions and the typed path writes every record
 * component. It does hold for a body already in record order, which is what the visualization service sends, and the last test pins that.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class OpenAggregateContractTest {

    private static final ObjectMapper STRICT = new ObjectMapper();
    private static final String SYNC_URL = "/OPEN/v3/query/sync";
    private static final String SEARCH_URL = "/OPEN/v3/search";
    private static final String BIN_URL = "/VIZ/bin/continuous";

    private static final String CLAUSE = "{\"operator\":\"AND\",\"phenotypicClauses\":["
        + "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demographics\\\\SEX\\\\\",\"not\":false,\"values\":[\"Male\",\"Female\"]},"
        + "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demographics\\\\AGE\\\\\",\"not\":false,\"min\":40,\"max\":65},"
        + "{\"phenotypicFilterType\":\"REQUIRED\",\"conceptPath\":\"\\\\phs000007\\\\pht000009\\\\phv00000543\\\\FL200\\\\\",\"not\":false}],"
        + "\"not\":false}";
    private static final String GENOMIC = "[{\"key\":\"Gene_with_variant\",\"values\":[\"APOE\"]}]";
    private static final String NO_GENOMIC = "[]";
    private static final String CONSENT_SELECT =
        "[\"\\\\_studies_consents\\\\\",\"\\\\_studies_consents\\\\phs000007\\\\\",\"\\\\_studies_consents\\\\phs000179\\\\\"]";

    private static final String CONSENTS_SEARCH_RESULT = "{\"results\":{\"phenotypes\":{\"\\\\_studies_consents\\\\\":{},"
        + "\"\\\\_studies_consents\\\\phs000007\\\\\":{},\"\\\\_studies_consents\\\\phs000179\\\\\":{}},\"info\":{}},"
        + "\"searchQuery\":\"\\\\_studies_consents\\\\\"}";
    private static final String CROSS_COUNTS =
        "{\"\\\\_studies_consents\\\\\":1234,\"\\\\_studies_consents\\\\phs000007\\\\\":900,\"\\\\_studies_consents\\\\phs000179\\\\\":5}";
    private static final String SEARCH_TERM_SENT =
        "{\"@type\":\"GeneralQueryRequest\",\"query\":\"\\\\_studies_consents\\\\\",\"resourceUUID\":null}";
    private static final String BINNING_SENT = "{\"query\":{\"\\\\demographics\\\\AGE\\\\\":{\"42\":100,\"43\":250,\"51\":8}},"
        + "\"ranges\":{\"\\\\demographics\\\\AGE\\\\\":{\"min\":0.0,\"max\":120.0}},\"maxBins\":50}";
    private static final String VCF = "CHROM\tPOSITION\tREF\tALT\tPatients with this variant in subset\n19\t44908684\tT\tC\t12/1234\n";

    static WireMockServer downstream;

    @BeforeAll
    static void start() {
        downstream = new WireMockServer(options().dynamicPort().http2PlainDisabled(true));
        downstream.start();
    }

    @AfterAll
    static void stop() {
        downstream.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("hpds.auth-url", () -> downstream.baseUrl() + "/PIC-SURE");
        registry.add("hpds.open-url", () -> downstream.baseUrl() + "/PIC-SURE");
        registry.add("aggregate.hpds-open-url", () -> downstream.baseUrl() + "/OPEN");
        registry.add("aggregate.visualization-url", () -> downstream.baseUrl() + "/VIZ");
        registry.add("aggregate.obfuscation.salt", () -> "pinned-salt");
        registry.add("spring.cache.type", () -> "none"); // assert per-request /search calls
        registry.add("consent.based.authorization.enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OperationsClient operationsClient;

    @BeforeEach
    void stubs() throws Exception {
        downstream.resetAll();
        downstream.stubFor(WireMock.post(urlEqualTo(SEARCH_URL)).willReturn(okJson(CONSENTS_SEARCH_RESULT)));
        // Concept-metadata searches: the overall range of AGE and every value of SEX, across the whole dataset.
        downstream.stubFor(
            WireMock.post(urlEqualTo(SEARCH_URL)).withRequestBody(matchingJsonPath("$.query", equalTo("\\demographics\\AGE\\")))
                .willReturn(okJson("{\"results\":{\"phenotypes\":{\"\\\\demographics\\\\AGE\\\\\":{\"min\":0,\"max\":120}}}}"))
        );
        downstream.stubFor(
            WireMock.post(urlEqualTo(SEARCH_URL)).withRequestBody(matchingJsonPath("$.query", equalTo("\\demographics\\SEX\\"))).willReturn(
                okJson("{\"results\":{\"phenotypes\":{\"\\\\demographics\\\\SEX\\\\\":{\"categoryValues\":[\"Female\",\"Male\"]}}}}")
            )
        );
        downstream.stubFor(
            WireMock.post(urlEqualTo(SYNC_URL)).withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo("CROSS_COUNT")))
                .willReturn(okJson(CROSS_COUNTS).withHeader("queryMetadata", "cross-count-query-id"))
        );
        Map<String, Integer> ageBins = new LinkedHashMap<>();
        ageBins.put("40 - 49", 350);
        ageBins.put("50 - 59", 8);
        downstream.stubFor(
            WireMock.post(urlEqualTo(BIN_URL))
                .willReturn(okJson(STRICT.writeValueAsString(new ContinuousBinningResponse(Map.of("\\demographics\\AGE\\", ageBins)))))
        );
    }

    /** One row per result type on the open allow-list: what HPDS answers, the body the base returned, and the calls the base made. */
    static Stream<Arguments> servedResultTypes() {
        return Stream.of(
            // COUNT runs as the study-consents CROSS_COUNT and answers with its rounded total.
            Arguments.of("COUNT", CROSS_COUNTS, "1235 ±10", List.of(SEARCH_URL, SYNC_URL)),
            // Default is total-only: the breakdown is computed but only the obfuscated total reaches the client.
            Arguments.of("CROSS_COUNT", CROSS_COUNTS, "{\"\\\\_studies_consents\\\\\":\"1235 ±10\"}", List.of(SEARCH_URL, SYNC_URL)),
            // Male (5) folds into the grouped bucket, which stays because Male is a possible value that is not named.
            Arguments.of(
                "CATEGORICAL_CROSS_COUNT", "{\"\\\\demographics\\\\SEX\\\\\":{\"Male\":5,\"Female\":700}}",
                "{\"\\\\demographics\\\\SEX\\\\\":{\"Female\":{\"count\":700,\"display\":\"700 ±5\",\"variance\":5},"
                    + "\"Other (grouped)\":{\"count\":0,\"display\":\"< 10\",\"variance\":9}}}",
                List.of(SYNC_URL, SEARCH_URL, SYNC_URL, SEARCH_URL)
            ),
            // Bins span AGE's overall range (from the metadata search) and are capped at 50.
            Arguments.of(
                "CONTINUOUS_CROSS_COUNT", "{\"\\\\demographics\\\\AGE\\\\\":{\"42\":100,\"43\":250,\"51\":8}}",
                "{\"\\\\demographics\\\\AGE\\\\\":{\"40 - 49\":{\"count\":350,\"display\":\"350 ±5\",\"variance\":5},"
                    + "\"50 - 59\":{\"count\":0,\"display\":\"< 10\",\"variance\":9}}}",
                List.of(SYNC_URL, SEARCH_URL, SYNC_URL, SEARCH_URL, BIN_URL)
            ),
            passThrough(
                "INFO_COLUMN_LISTING",
                "[{\"key\":\"Gene_with_variant\",\"description\":\"The official symbol for a gene affected by a variant.\","
                    + "\"continuous\":false,\"min\":null,\"max\":null}]"
            ), passThrough("AGGREGATE_VCF_EXCERPT", VCF), passThrough("VCF_EXCERPT", VCF)
        );
    }

    private static Arguments passThrough(String resultType, String hpdsBody) {
        return Arguments.of(resultType, hpdsBody, hpdsBody, List.of(SYNC_URL));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servedResultTypes")
    void responseAndDownstreamCallsMatchTheUntypedPath(String resultType, String hpdsBody, String expectedBody, List<String> expectedCalls)
        throws Exception {
        stubPrimary(resultType, hpdsBody);

        MvcResult result =
            mockMvc.perform(open("/hpds/open/query/sync").content(frontendSyncBody(resultType))).andExpect(status().isOk()).andReturn();

        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(expectedBody);
        assertThat(result.getResponse().getContentType()).isEqualTo(MediaType.APPLICATION_JSON_VALUE);
        boolean crossCountShaped = "CROSS_COUNT".equals(resultType) || "COUNT".equals(resultType);
        assertThat(result.getResponse().getHeader("queryMetadata")).isEqualTo(crossCountShaped ? "cross-count-query-id" : "hpds-query-id");

        List<LoggedRequest> sent = sent();
        assertThat(sent).extracting(LoggedRequest::getUrl).containsExactlyElementsOf(expectedCalls);
        boolean primarySeen = crossCountShaped;
        for (LoggedRequest request : sent) {
            if (SEARCH_URL.equals(request.getUrl())) {
                assertThat(request.getBodyAsString())
                    .isIn(SEARCH_TERM_SENT, searchSent("\\demographics\\AGE\\"), searchSent("\\demographics\\SEX\\"));
            } else if (BIN_URL.equals(request.getUrl())) {
                assertThat(STRICT.readTree(request.getBodyAsString())).isEqualTo(STRICT.readTree(BINNING_SENT));
            } else if (primarySeen) {
                assertThat(canonical(request.getBodyAsString())).isEqualTo(canonical(untypedCrossCountSent(NO_GENOMIC)));
            } else {
                assertThat(canonical(request.getBodyAsString())).isEqualTo(canonical(frontendSyncBody(resultType)));
                primarySeen = true;
            }
        }
    }

    @Test
    void asyncCrossCountStoresAndDispatchesTheSameQueryAsTheUntypedPath() throws Exception {
        downstream.stubFor(
            WireMock.post(urlEqualTo("/PIC-SURE/v3/query")).willReturn(okJson("{\"resourceResultId\":\"rr-1\",\"status\":\"PENDING\"}"))
        );
        when(operationsClient.save(any())).thenReturn(UUID.randomUUID());

        mockMvc.perform(open("/hpds/open/query").content(frontendBody("CROSS_COUNT"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.resourceResultId").value("rr-1"));

        List<LoggedRequest> sent = sent();
        assertThat(sent).extracting(LoggedRequest::getUrl).containsExactly(SEARCH_URL, "/PIC-SURE/v3/query");
        assertThat(sent.get(0).getBodyAsString()).isEqualTo(SEARCH_TERM_SENT);
        assertThat(canonical(sent.get(1).getBodyAsString())).isEqualTo(canonical(untypedCrossCountSent(GENOMIC)));
    }

    @Test
    void asyncSubmitStoresTheTypedQueryAndMetadataEchoesEveryMember() throws Exception {
        downstream.stubFor(
            WireMock.post(urlEqualTo("/PIC-SURE/v3/query")).willReturn(okJson("{\"resourceResultId\":\"rr-1\",\"status\":\"PENDING\"}"))
        );
        UUID picsureId = UUID.randomUUID();
        when(operationsClient.save(any())).thenReturn(picsureId);

        mockMvc.perform(open("/hpds/open/query").content(frontendBody("COUNT"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.picsureResultId").value(picsureId.toString()));

        ArgumentCaptor<SaveQueryRequest> saved = ArgumentCaptor.forClass(SaveQueryRequest.class);
        verify(operationsClient).save(saved.capture());
        String stored = saved.getValue().query();
        Query storedQuery = STRICT.treeToValue(STRICT.readTree(stored).get("query"), Query.class);
        Query submitted = STRICT.treeToValue(STRICT.readTree(frontendBody("COUNT")).get("query"), Query.class);
        assertThat(storedQuery).isEqualTo(submitted);

        when(operationsClient.get(picsureId)).thenReturn(new StoredQuery(picsureId, stored, "rr-1", "PENDING", "3", null));

        mockMvc.perform(get("/hpds/open/query/{id}/metadata", picsureId).header(GatewayUserResolver.HEADER_USER_ID, "auth0|alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.picsureResultId").value(picsureId.toString()))
            .andExpect(jsonPath("$.resultMetadata.queryJson.query.select").isArray())
            .andExpect(jsonPath("$.resultMetadata.queryJson.query.authorizationFilters").isArray())
            .andExpect(jsonPath("$.resultMetadata.queryJson.query.phenotypicClause.phenotypicClauses").isArray())
            .andExpect(jsonPath("$.resultMetadata.queryJson.query.genomicFilters[0].key").value("Gene_with_variant"))
            .andExpect(jsonPath("$.resultMetadata.queryJson.query.expectedResultType").value("COUNT"))
            .andExpect(jsonPath("$.resultMetadata.queryJson.query", hasKey("picsureId")))
            .andExpect(jsonPath("$.resultMetadata.queryJson.query", hasKey("id")));
    }

    @Test
    void bodyAlreadyInRecordOrderGoesToHpdsByteForByte() throws Exception {
        String fromVisualization = STRICT.writeValueAsString(
            new GeneralQueryRequest()
                .setQuery(STRICT.treeToValue(STRICT.readTree(frontendSyncBody("INFO_COLUMN_LISTING")).get("query"), Query.class))
        );
        stubPrimary("INFO_COLUMN_LISTING", "[]");

        mockMvc.perform(open("/hpds/open/query/sync").content(fromVisualization)).andExpect(status().isOk());

        assertThat(sent()).hasSize(1);
        assertThat(sent().get(0).getBodyAsString()).isEqualTo(fromVisualization);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COUNT", "CROSS_COUNT"})
    void crossCountWithoutTheTotalIs502AndLogsAnError(String resultType) throws Exception {
        downstream.stubFor(
            WireMock.post(urlEqualTo(SYNC_URL)).withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo("CROSS_COUNT")))
                .willReturn(okJson("{\"\\\\_studies_consents\\\\phs000007\\\\\":900,\"\\\\_studies_consents\\\\phs000179\\\\\":5}"))
        );
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        handlerLogger.addAppender(logs);
        try {
            mockMvc.perform(open("/hpds/open/query/sync").content(frontendSyncBody(resultType))).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.errorType").value("upstream_unavailable"));
        } finally {
            handlerLogger.detachAppender(logs);
        }

        assertThat(logs.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getThrowableProxy().getMessage()).contains("no \\_studies_consents\\ total (2 other keys)");
        });
    }

    // OBSERVATION_CROSS_COUNT and VARIANT_COUNT_FOR_QUERY return exact counts for the cohort, so they are not served.
    @ParameterizedTest
    @ValueSource(strings = {"DATAFRAME", "OBSERVATION_CROSS_COUNT", "VARIANT_COUNT_FOR_QUERY"})
    void resultTypeOffTheAllowListIs400AndReachesNothing(String resultType) throws Exception {
        mockMvc.perform(open("/hpds/open/query/sync").content(frontendSyncBody(resultType))).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errorType").value("bad_request"))
            .andExpect(jsonPath("$.message").value("Incorrect result type: " + resultType));

        downstream.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void v1BodyIs400OnBothOpenEndpoints() throws Exception {
        String v1 = "{\"query\":{\"expectedResultType\":\"COUNT\",\"fields\":[\"\\\\demographics\\\\AGE\\\\\"],"
            + "\"numericFilters\":{\"\\\\demographics\\\\AGE\\\\\":{\"min\":40}}}}";

        for (String path : List.of("/hpds/open/query/sync", "/hpds/open/query")) {
            mockMvc.perform(open(path).content(v1)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(PicsureExceptionAdvice.BODY_UNREADABLE));
        }

        downstream.verify(0, anyRequestedFor(anyUrl()));
        verifyNoInteractions(operationsClient);
    }

    private static String searchSent(String concept) throws Exception {
        return "{\"@type\":\"GeneralQueryRequest\",\"query\":" + STRICT.writeValueAsString(concept) + ",\"resourceUUID\":null}";
    }

    private void stubPrimary(String resultType, String hpdsBody) {
        if ("CROSS_COUNT".equals(resultType) || "COUNT".equals(resultType)) {
            return;
        }
        downstream.stubFor(
            WireMock.post(urlEqualTo(SYNC_URL)).withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo(resultType)))
                .willReturn(aResponse().withStatus(200).withHeader("queryMetadata", "hpds-query-id").withBody(hpdsBody))
        );
    }

    private static MockHttpServletRequestBuilder open(String path) {
        return post(path).header(GatewayUserResolver.HEADER_USER_ID, "auth0|alice").contentType(MediaType.APPLICATION_JSON);
    }

    /** The frontend's body: every query member present, clauses without a type key, and not on every clause. */
    private static String frontendBody(String resultType) {
        return frontendBody(resultType, GENOMIC);
    }

    /** The frontend's open access body: the same shape with genomic filters empty, since Discover does not allow them. */
    private static String frontendSyncBody(String resultType) {
        return frontendBody(resultType, NO_GENOMIC);
    }

    private static String frontendBody(String resultType, String genomicFilters) {
        return "{\"query\":{\"select\":[\"\\\\demographics\\\\SEX\\\\\"],\"authorizationFilters\":[],\"phenotypicClause\":" + CLAUSE
            + ",\"genomicFilters\":" + genomicFilters + ",\"expectedResultType\":\"" + resultType + "\",\"picsureId\":null,\"id\":null}}";
    }

    /** What the untyped path sent for the cross count: the client's query with select replaced and the result type forced. */
    private static String untypedCrossCountSent(String genomicFilters) {
        return "{\"@type\":\"GeneralQueryRequest\",\"query\":{\"select\":" + CONSENT_SELECT + ",\"authorizationFilters\":[],"
            + "\"phenotypicClause\":" + CLAUSE + ",\"genomicFilters\":" + genomicFilters
            + ",\"expectedResultType\":\"CROSS_COUNT\",\"picsureId\":null,\"id\":null},\"resourceUUID\":null}";
    }

    private static List<LoggedRequest> sent() {
        List<ServeEvent> events = new ArrayList<>(downstream.getAllServeEvents());
        Collections.reverse(events);
        return events.stream().map(ServeEvent::getRequest).toList();
    }

    private static String canonical(String envelope) throws Exception {
        return STRICT.writeValueAsString(STRICT.treeToValue(STRICT.readTree(envelope).get("query"), Query.class));
    }
}
