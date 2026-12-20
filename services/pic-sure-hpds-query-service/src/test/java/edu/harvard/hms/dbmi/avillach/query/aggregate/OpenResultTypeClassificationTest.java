package edu.harvard.hms.dbmi.avillach.query.aggregate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;

import edu.harvard.dbmi.avillach.domain.ContinuousBinningResponse;
import edu.harvard.dbmi.avillach.domain.SaveQueryRequest;
import edu.harvard.dbmi.avillach.domain.StoredQuery;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.query.operations.OperationsClient;

/**
 * Classifies every {@link ResultType} constant against both open access submits, {@code POST /hpds/open/query/sync} and
 * {@code POST /hpds/open/query}, with obfuscation enabled, and pins what each route does with it.
 *
 * <p>The classifications in {@link #CLASSIFIED} record the behavior of the code today, pending a decision on open access policy. They are
 * not that policy. The published open access description says genomic result types, participant-level results and asynchronous submits are
 * all unavailable, while the sync allow-list serves {@code INFO_COLUMN_LISTING}, {@code VCF_EXCERPT} and {@code AGGREGATE_VCF_EXCERPT} raw,
 * and the async submit accepts every result type and every genomic filter and dispatches it as sent. When the policy is decided, the rows
 * here change with the code.
 *
 * <p>A result type added to {@link ResultType} without a row in {@link #CLASSIFIED} fails {@link #everyResultTypeIsClassified}, and its
 * cases in the parameterized tests, until someone decides how open access treats it.
 *
 * <p>With obfuscation disabled the open routes are a full pass-through for every result type. That mode is outside this test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class OpenResultTypeClassificationTest {

    /** What {@code POST /hpds/open/query/sync} does with a result type when obfuscation is enabled. */
    enum SyncOutcome {
        /** Answered 400 before any downstream request. */
        REJECTED,
        /** Answered 200 with a body that differs from what HPDS returned. */
        OBFUSCATED,
        /** Answered 200 with exactly what HPDS returned. */
        RAW_PASS_THROUGH
    }

    /** What {@code POST /hpds/open/query} does with a result type when obfuscation is enabled. */
    enum AsyncOutcome {
        /** Accepted, and dispatched to HPDS as a {@code CROSS_COUNT} whose {@code select} is the study-consents list. */
        ACCEPTED_CONSENT_SCOPED,
        /** Accepted, and dispatched to HPDS with the result type and query the caller sent. */
        ACCEPTED_AS_SENT
    }

    /** The outcome of one result type on each open submit. */
    record Classification(SyncOutcome sync, AsyncOutcome async) {
    }

    private static final Map<ResultType, Classification> CLASSIFIED = classifications();

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USER = "auth0|alice";
    private static final String SYNC_URL = "/OPEN/v3/query/sync";
    private static final String SEARCH_URL = "/OPEN/v3/search";
    private static final String BIN_URL = "/VIZ/bin/continuous";
    private static final String ASYNC_URL = "/PIC-SURE/v3/query";

    private static final String CLAUSE = "{\"operator\":\"AND\",\"phenotypicClauses\":["
        + "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demographics\\\\SEX\\\\\",\"not\":false,\"values\":[\"Male\",\"Female\"]},"
        + "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demographics\\\\AGE\\\\\",\"not\":false,\"min\":40,\"max\":65}],"
        + "\"not\":false}";
    private static final String GENOMIC = "[{\"key\":\"Gene_with_variant\",\"values\":[\"APOE\"]}]";
    private static final String NO_GENOMIC = "[]";
    private static final String CONSENT_SELECT =
        "[\"\\\\_studies_consents\\\\\",\"\\\\_studies_consents\\\\phs000007\\\\\",\"\\\\_studies_consents\\\\phs000179\\\\\"]";
    private static final String CONSENTS_SEARCH_RESULT = "{\"results\":{\"phenotypes\":{\"\\\\_studies_consents\\\\\":{},"
        + "\"\\\\_studies_consents\\\\phs000007\\\\\":{},\"\\\\_studies_consents\\\\phs000179\\\\\":{}},\"info\":{}}}";
    private static final String CROSS_COUNTS =
        "{\"\\\\_studies_consents\\\\\":1234,\"\\\\_studies_consents\\\\phs000007\\\\\":900,\"\\\\_studies_consents\\\\phs000179\\\\\":5}";
    private static final String CATEGORICAL_COUNTS = "{\"\\\\demographics\\\\SEX\\\\\":{\"Male\":5,\"Female\":700}}";
    private static final String CONTINUOUS_COUNTS = "{\"\\\\demographics\\\\AGE\\\\\":{\"42\":100,\"43\":250,\"51\":8}}";
    private static final String PARTICIPANT_ROWS = "Patient ID,\\demographics\\SEX\\,\\demographics\\AGE\\\n101,Female,42\n102,Male,51\n";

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
        registry.add("aggregate.obfuscation.enabled", () -> true);
        registry.add("aggregate.obfuscation.salt", () -> "pinned-salt");
        registry.add("spring.cache.type", () -> "none");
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
            WireMock.post(urlEqualTo(BIN_URL)).willReturn(
                okJson(
                    JSON.writeValueAsString(
                        new ContinuousBinningResponse(Map.of("\\demographics\\AGE\\", Map.of("40 - 49", 350, "50 - 59", 8)))
                    )
                )
            )
        );
        for (ResultType type : ResultType.values()) {
            downstream.stubFor(
                WireMock.post(urlEqualTo(SYNC_URL)).withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo(type.name())))
                    .willReturn(aResponse().withStatus(200).withBody(rawBody(type)))
            );
        }
        downstream
            .stubFor(WireMock.post(urlEqualTo(ASYNC_URL)).willReturn(okJson("{\"resourceResultId\":\"rr-1\",\"status\":\"PENDING\"}")));
    }

    @Test
    void everyResultTypeIsClassified() {
        assertThat(CLASSIFIED.keySet()).as("every ResultType needs a row in CLASSIFIED").isEqualTo(EnumSet.allOf(ResultType.class));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ResultType.class)
    void syncSubmitMatchesItsClassification(ResultType type) throws Exception {
        SyncOutcome expected = classificationOf(type).sync();
        String body = submitBody(type, NO_GENOMIC);

        if (expected == SyncOutcome.REJECTED) {
            mockMvc.perform(open(post("/hpds/open/query/sync")).content(body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Incorrect result type: " + type));
            downstream.verify(0, anyRequestedFor(anyUrl()));
            return;
        }

        MvcResult result = mockMvc.perform(open(post("/hpds/open/query/sync")).content(body)).andExpect(status().isOk()).andReturn();
        String answered = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (expected == SyncOutcome.OBFUSCATED) {
            assertThat(answered).isNotEqualTo(rawBody(type)).isNotEqualTo(rawBody(ResultType.CROSS_COUNT));
        } else {
            assertThat(answered).isEqualTo(rawBody(type));
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ResultType.class)
    void asyncSubmitMatchesItsClassification(ResultType type) throws Exception {
        AsyncOutcome expected = classificationOf(type).async();
        when(operationsClient.save(any())).thenReturn(UUID.randomUUID());

        mockMvc.perform(open(post("/hpds/open/query")).content(submitBody(type, NO_GENOMIC))).andExpect(status().isOk())
            .andExpect(jsonPath("$.resourceResultId").value("rr-1"));

        if (expected == AsyncOutcome.ACCEPTED_CONSENT_SCOPED) {
            downstream.verify(
                postRequestedFor(urlEqualTo(ASYNC_URL))
                    .withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo(ResultType.CROSS_COUNT.name())))
                    .withRequestBody(matchingJsonPath("$.query.select", equalToJson(CONSENT_SELECT)))
            );
        } else {
            downstream.verify(0, postRequestedFor(urlEqualTo(SEARCH_URL)));
            downstream.verify(
                postRequestedFor(urlEqualTo(ASYNC_URL))
                    .withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo(type.name())))
                    .withRequestBody(matchingJsonPath("$.query.select", equalToJson("[\"\\\\demographics\\\\SEX\\\\\"]")))
            );
        }
    }

    /**
     * Today an open async {@code DATAFRAME} is stored with no owner, and its result read returns the participant-level rows HPDS produced,
     * byte for byte.
     */
    @Test
    void asyncDataframeResultIsReturnedAsHpdsProducedIt() throws Exception {
        UUID picsureId = UUID.randomUUID();
        when(operationsClient.save(any())).thenReturn(picsureId);
        mockMvc.perform(open(post("/hpds/open/query")).content(submitBody(ResultType.DATAFRAME, NO_GENOMIC))).andExpect(status().isOk());
        ArgumentCaptor<SaveQueryRequest> saved = ArgumentCaptor.forClass(SaveQueryRequest.class);
        verify(operationsClient).save(saved.capture());
        when(operationsClient.get(picsureId))
            .thenReturn(new StoredQuery(picsureId, saved.getValue().query(), "rr-1", "AVAILABLE", "3", null));
        downstream.stubFor(
            WireMock.post(urlEqualTo(ASYNC_URL + "/rr-1/result"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", MediaType.TEXT_PLAIN_VALUE).withBody(PARTICIPANT_ROWS))
        );

        MvcResult result = mockMvc.perform(open(get("/hpds/open/query/{id}/result", picsureId))).andExpect(status().isOk()).andReturn();

        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(PARTICIPANT_ROWS);
    }

    /** Today the sync submit refuses {@code genomicFilters} and the async submit forwards them to HPDS unchanged. */
    @Test
    void genomicFiltersAreRefusedOnSyncAndForwardedOnAsync() throws Exception {
        mockMvc.perform(open(post("/hpds/open/query/sync")).content(submitBody(ResultType.COUNT, GENOMIC)))
            .andExpect(status().isBadRequest());
        downstream.verify(0, anyRequestedFor(anyUrl()));
        verifyNoInteractions(operationsClient);

        when(operationsClient.save(any())).thenReturn(UUID.randomUUID());
        mockMvc.perform(open(post("/hpds/open/query")).content(submitBody(ResultType.COUNT, GENOMIC))).andExpect(status().isOk());

        downstream.verify(
            postRequestedFor(urlEqualTo(ASYNC_URL)).withRequestBody(matchingJsonPath("$.query.genomicFilters", equalToJson(GENOMIC)))
        );
    }

    private static Map<ResultType, Classification> classifications() {
        Map<ResultType, Classification> rows = new EnumMap<>(ResultType.class);
        rows.put(ResultType.COUNT, new Classification(SyncOutcome.OBFUSCATED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.CROSS_COUNT, new Classification(SyncOutcome.OBFUSCATED, AsyncOutcome.ACCEPTED_CONSENT_SCOPED));
        rows.put(ResultType.CATEGORICAL_CROSS_COUNT, new Classification(SyncOutcome.OBFUSCATED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.CONTINUOUS_CROSS_COUNT, new Classification(SyncOutcome.OBFUSCATED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.INFO_COLUMN_LISTING, new Classification(SyncOutcome.RAW_PASS_THROUGH, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.VCF_EXCERPT, new Classification(SyncOutcome.RAW_PASS_THROUGH, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.AGGREGATE_VCF_EXCERPT, new Classification(SyncOutcome.RAW_PASS_THROUGH, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.OBSERVATION_CROSS_COUNT, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.VARIANT_COUNT_FOR_QUERY, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.VARIANT_LIST_FOR_QUERY, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.DATAFRAME, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.DATAFRAME_TIMESERIES, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.DATAFRAME_PFB, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        rows.put(ResultType.PATIENTS, new Classification(SyncOutcome.REJECTED, AsyncOutcome.ACCEPTED_AS_SENT));
        return rows;
    }

    private static Classification classificationOf(ResultType type) {
        Classification classification = CLASSIFIED.get(type);
        assertThat(classification).as("%s has no row in CLASSIFIED; decide how open access treats it", type).isNotNull();
        return classification;
    }

    /** The body the HPDS stub answers a sync query of the given type with. */
    private static String rawBody(ResultType type) {
        return switch (type) {
            case CROSS_COUNT -> CROSS_COUNTS;
            case CATEGORICAL_CROSS_COUNT -> CATEGORICAL_COUNTS;
            case CONTINUOUS_CROSS_COUNT -> CONTINUOUS_COUNTS;
            default -> "raw " + type.name() + " body";
        };
    }

    private static MockHttpServletRequestBuilder open(MockHttpServletRequestBuilder request) {
        return request.header(GatewayUserResolver.HEADER_USER_ID, USER).contentType(MediaType.APPLICATION_JSON);
    }

    private static String submitBody(ResultType type, String genomicFilters) {
        return "{\"query\":{\"select\":[\"\\\\demographics\\\\SEX\\\\\"],\"authorizationFilters\":[],\"phenotypicClause\":" + CLAUSE
            + ",\"genomicFilters\":" + genomicFilters + ",\"expectedResultType\":\"" + type.name() + "\",\"picsureId\":null,\"id\":null}}";
    }
}
