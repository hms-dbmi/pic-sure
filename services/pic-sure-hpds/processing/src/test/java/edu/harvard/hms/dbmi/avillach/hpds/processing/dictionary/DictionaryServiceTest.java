package edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DictionaryServiceTest {

    private static final String BASE_URL = "http://dictionary-api";
    private static final String EXPORT_URL = BASE_URL + "/internal/concepts/export-metadata";
    private static final String TOKEN = "shared-secret";

    @Mock
    private RestTemplate restTemplate;

    @Captor
    private ArgumentCaptor<HttpEntity<ConceptExportRequest>> requestCaptor;

    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(DictionaryService.class);

    @BeforeEach
    void attachLogAppender() {
        logAppender.start();
        serviceLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogAppender() {
        serviceLogger.detachAppender(logAppender);
    }

    private static Concept concept(String path) {
        return new Concept(path, path, path, "dataset", "description", null);
    }

    private List<String> warnings() {
        return logAppender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private void stubDictionaryAnswering(ConceptExportResponse response) {
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenReturn(ResponseEntity.ok(response));
    }

    private static List<String> paths(int count) {
        return IntStream.range(0, count).mapToObj(index -> "\\study\\concept" + index + "\\").toList();
    }

    private void stubEchoingDictionary(String url) {
        stubEchoingDictionary(url, List.of());
    }

    private void stubEchoingDictionary(String url, List<String> unservedMetaKeys) {
        when(restTemplate.exchange(eq(url), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenAnswer(invocation -> {
                HttpEntity<ConceptExportRequest> request = invocation.getArgument(2);
                List<Concept> concepts = request.getBody().conceptPaths().stream().map(DictionaryServiceTest::concept).toList();
                return ResponseEntity.ok(new ConceptExportResponse(concepts, unservedMetaKeys));
            });
    }

    @Test
    void getConcepts_dictionaryNotConfiguredToExportDrsUri_returnsEveryConceptAndWarnsOnceAcrossBatches() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 2, restTemplate);
        List<String> conceptPaths = paths(5);
        stubEchoingDictionary(EXPORT_URL, List.of("drs_uri"));

        List<Concept> concepts = dictionaryService.getConcepts(conceptPaths);

        verify(restTemplate, times(3))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class));
        assertEquals(conceptPaths.stream().map(DictionaryServiceTest::concept).toList(), concepts);
        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export drs_uri"), warning);
        assertTrue(warning.contains("without that metadata for some or all concepts"), warning);
        assertTrue(warning.contains("Add drs_uri to the dictionary property metadata.internal_export_keys"), warning);
        assertFalse(warning.contains(TOKEN), warning);
        assertFalse(warning.contains(BASE_URL), warning);
        assertFalse(warning.contains(conceptPaths.getFirst()), warning);
    }

    @Test
    void getConcepts_onlyOneBatchReportsDrsUriUnserved_keepsTheServedDrsUrisAndStillWarnsOnce() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1, restTemplate);
        Concept firstServed = new Concept("\\study\\a\\", "a", "A", "study", "first", Map.of("drs_uri", "[\"drs://a\"]"));
        Concept unserved = new Concept("\\study\\b\\", "b", "B", "study", "second", Map.of());
        Concept lastServed = new Concept("\\study\\c\\", "c", "C", "study", "third", Map.of("drs_uri", "[\"drs://c\"]"));
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(firstServed), List.of())))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(unserved), List.of("drs_uri"))))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(lastServed), List.of())));

        List<Concept> concepts = dictionaryService.getConcepts(List.of("\\study\\a\\", "\\study\\b\\", "\\study\\c\\"));

        assertEquals(List.of(firstServed, unserved, lastServed), concepts);
        assertEquals(
            List.of(Map.of("drs_uri", "[\"drs://a\"]"), Map.of(), Map.of("drs_uri", "[\"drs://c\"]")),
            concepts.stream().map(Concept::meta).toList()
        );
        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export drs_uri"), warning);
        assertTrue(warning.contains("for some or all concepts"), warning);
    }

    @Test
    void getConcepts_dictionaryExportsDrsUri_returnsItAndLogsNoWarning() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        Concept withDrsUri = new Concept("\\study\\a\\", "a", "A", "study", "first", Map.of("drs_uri", "[\"drs://a\"]"));
        stubDictionaryAnswering(new ConceptExportResponse(List.of(withDrsUri), List.of()));

        List<Concept> concepts = dictionaryService.getConcepts(List.of("\\study\\a\\"));

        assertEquals(List.of(withDrsUri), concepts);
        assertEquals(List.of(), warnings());
    }

    @Test
    void getConcepts_dictionaryReportsOnlyAKeyHpdsDidNotAskFor_logsNoWarning() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        stubDictionaryAnswering(new ConceptExportResponse(List.of(concept("a")), List.of("dcc")));

        assertEquals(List.of(concept("a")), dictionaryService.getConcepts(List.of("a")));

        assertEquals(List.of(), warnings());
    }

    @Test
    void getConcepts_dictionaryReportsARequestedKeyAndOneHpdsDidNotAskFor_warnsOnceNamingOnlyTheRequestedKey() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        stubDictionaryAnswering(new ConceptExportResponse(List.of(concept("a")), List.of("dcc", "drs_uri")));

        assertEquals(List.of(concept("a")), dictionaryService.getConcepts(List.of("a")));

        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export drs_uri,"), warning);
        assertFalse(warning.contains("dcc"), warning);
    }

    @Test
    void getConcepts_anotherRequestedKeyReportedUnserved_warnsOnceNamingThatKeyAndNotTheServedOne() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 2, restTemplate, List.of("drs_uri", "dcc"));
        List<String> conceptPaths = paths(3);
        stubEchoingDictionary(EXPORT_URL, List.of("dcc"));

        dictionaryService.getConcepts(conceptPaths);

        verify(restTemplate, times(2))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), requestCaptor.capture(), eq(ConceptExportResponse.class));
        assertEquals(
            List.of(List.of("drs_uri", "dcc"), List.of("drs_uri", "dcc")),
            requestCaptor.getAllValues().stream().map(request -> request.getBody().metaKeys()).toList()
        );
        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export dcc,"), warning);
        assertTrue(warning.contains("Add dcc to the dictionary property metadata.internal_export_keys"), warning);
        assertFalse(warning.contains("drs_uri"), warning);
        assertFalse(warning.contains(TOKEN), warning);
        assertFalse(warning.contains(BASE_URL), warning);
        assertFalse(warning.contains(conceptPaths.getFirst()), warning);
    }

    @Test
    void getConcepts_batchesReportDifferentRequestedKeysUnserved_warnsOnceNamingEachInRequestOrder() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1, restTemplate, List.of("drs_uri", "dcc"));
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(), List.of("dcc"))))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(), List.of("values"))))
            .thenReturn(ResponseEntity.ok(new ConceptExportResponse(List.of(), List.of("drs_uri", "dcc"))));

        dictionaryService.getConcepts(paths(3));

        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export drs_uri, dcc,"), warning);
        assertTrue(warning.contains("Add drs_uri, dcc to the dictionary property metadata.internal_export_keys"), warning);
        assertFalse(warning.contains("values"), warning);
    }

    @Test
    void getConcepts_bodyWithoutConcepts_throwsUnavailableNamingUrlAndLogsNoWarning() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        stubDictionaryAnswering(new ConceptExportResponse(null, List.of("drs_uri")));

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("concepts"), thrown.getMessage());
        assertEquals(List.of(), warnings());
    }

    @Test
    void getConcepts_bodyWithoutUnservedMetaKeys_throwsUnavailableNamingUrl() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        stubDictionaryAnswering(new ConceptExportResponse(List.of(concept("a")), null));

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("unservedMetaKeys"), thrown.getMessage());
    }

    @Test
    void getConcepts_morePathsThanBatchSize_postsEachBatchAndConcatenates() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        List<String> conceptPaths = paths(2500);
        stubEchoingDictionary(EXPORT_URL);

        List<Concept> concepts = dictionaryService.getConcepts(conceptPaths);

        verify(restTemplate, times(3))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), requestCaptor.capture(), eq(ConceptExportResponse.class));
        assertEquals(
            List.of(1000, 1000, 500), requestCaptor.getAllValues().stream().map(request -> request.getBody().conceptPaths().size()).toList()
        );
        assertEquals(conceptPaths, concepts.stream().map(Concept::conceptPath).toList());
    }

    @Test
    void getConcepts_everyBatch_asksOnlyForDrsUriAndSendsTheTokenAndClientTypeHeaders() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 2, restTemplate);
        List<String> conceptPaths = paths(3);
        stubEchoingDictionary(EXPORT_URL);

        dictionaryService.getConcepts(conceptPaths);

        verify(restTemplate, times(2))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), requestCaptor.capture(), eq(ConceptExportResponse.class));
        assertEquals(
            List.of(
                new ConceptExportRequest(conceptPaths.subList(0, 2), List.of("drs_uri")),
                new ConceptExportRequest(conceptPaths.subList(2, 3), List.of("drs_uri"))
            ), requestCaptor.getAllValues().stream().map(HttpEntity::getBody).toList()
        );
        for (HttpEntity<ConceptExportRequest> request : requestCaptor.getAllValues()) {
            assertEquals(List.of(TOKEN), request.getHeaders().get("X-PIC-SURE-INTERNAL-TOKEN"));
            assertEquals(List.of("hpds"), request.getHeaders().get("X-Client-Type"));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void getConcepts_blankToken_throwsUnavailableNamingPropertyWithoutCalling(String token) {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, token, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("picsure.internal.token"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("PICSURE_INTERNAL_TOKEN"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @ParameterizedTest
    @EnumSource(value = HttpStatus.class, names = {"UNAUTHORIZED", "FORBIDDEN"})
    void getConcepts_dictionaryRejectsTheToken_throwsUnavailablePointingAtTheTokenWithoutPrintingIt(HttpStatus status) {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        HttpClientErrorException cause = HttpClientErrorException.create(status, status.getReasonPhrase(), HttpHeaders.EMPTY, null, null);
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenThrow(cause);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("picsure.internal.token"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(String.valueOf(status.value())), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertFalse(thrown.getMessage().contains(TOKEN), thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    @Test
    void getConcepts_badRequest_throwsUnavailableWithoutBlamingTheAllowlistEvenWhenTheBodyNamesAnUnservedKey() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        List<String> conceptPaths = paths(2);
        HttpClientErrorException cause = HttpClientErrorException.create(
            HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY,
            "{\"concepts\":[],\"unservedMetaKeys\":[\"drs_uri\"]}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8
        );
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenThrow(cause);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(conceptPaths));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("rejected the request"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("400"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("drs_uri"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("metadata.internal_export_keys"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("unservedMetaKeys"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains(TOKEN), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("picsure.internal.token"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains(conceptPaths.get(0)), thrown.getMessage());
        assertSame(cause, thrown.getCause());
        assertEquals(List.of(), warnings());
    }

    @Test
    void getConcepts_otherClientError_throwsUnavailableNamingUrlNotTheTokenOrTheAllowlistProperty() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class))).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, "response-body-text".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8
            )
        );

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("rejected the request"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("404"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("response-body-text"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("picsure.internal.token"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("metadata.internal_export_keys"), thrown.getMessage());
    }

    @Test
    void getConcepts_serverError_throwsUnavailableWithoutNamingTheAllowlistProperty() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        HttpServerErrorException cause =
            HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", HttpHeaders.EMPTY, null, null);
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenThrow(cause);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("metadata.internal_export_keys"), thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    @Test
    void getConcepts_restClientException_throwsUnavailableNamingUrl() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        ResourceAccessException cause = new ResourceAccessException("connection refused");
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenThrow(cause);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    @Test
    void getConcepts_nullBody_throwsUnavailableNamingUrl() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 1000, restTemplate);
        when(restTemplate.exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class)))
            .thenReturn(ResponseEntity.ok().build());

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains(EXPORT_URL), thrown.getMessage());
    }

    @Test
    void getConcepts_blankUrl_throwsUnavailableNamingPropertyWithoutCalling() {
        DictionaryService dictionaryService = new DictionaryService("  ", TOKEN, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("dictionary.url"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void getConcepts_urlWithoutScheme_throwsUnavailableNamingPropertyAndValueWithoutCalling() {
        DictionaryService dictionaryService = new DictionaryService("dictionary-api", TOKEN, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("dictionary.url"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("dictionary-api"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void getConcepts_urlWithUnsupportedScheme_throwsUnavailableNamingPropertyAndValueWithoutCalling() {
        DictionaryService dictionaryService = new DictionaryService("ftp://dictionary-api", TOKEN, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("dictionary.url"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("ftp://dictionary-api"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void getConcepts_urlThatIsNotAUri_throwsUnavailableNamingPropertyAndValueWithoutCalling() {
        DictionaryService dictionaryService = new DictionaryService("http://dictionary api", TOKEN, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("dictionary.url"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("http://dictionary api"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void getConcepts_urlWithoutHost_throwsUnavailableNamingPropertyAndValueWithoutCalling() {
        DictionaryService dictionaryService = new DictionaryService("http:///concepts", TOKEN, 1000, restTemplate);

        DictionaryUnavailableException thrown =
            assertThrows(DictionaryUnavailableException.class, () -> dictionaryService.getConcepts(paths(2)));

        assertTrue(thrown.getMessage().contains("dictionary.url"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("http:///concepts"), thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void getConcepts_urlWithSurroundingWhitespaceAndUppercaseScheme_isAccepted() {
        DictionaryService dictionaryService = new DictionaryService("  HTTP://dictionary-api  ", TOKEN, 1000, restTemplate);
        stubEchoingDictionary("HTTP://dictionary-api/internal/concepts/export-metadata");

        List<Concept> concepts = dictionaryService.getConcepts(paths(2));

        assertEquals(2, concepts.size());
    }

    @Test
    void getConcepts_trailingSlashOnBaseUrl_isNormalized() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL + "/", TOKEN, 1000, restTemplate);
        stubEchoingDictionary(EXPORT_URL);

        List<Concept> concepts = dictionaryService.getConcepts(paths(2));

        assertEquals(2, concepts.size());
    }

    @Test
    void constructor_batchSizeBelowOne_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> new DictionaryService(BASE_URL, TOKEN, 0, restTemplate));
    }

    @Test
    void constructor_batchSizeAboveTheDictionaryRequestCap_isRejectedNamingPropertyValueAndCap() {
        IllegalArgumentException thrown =
            assertThrows(IllegalArgumentException.class, () -> new DictionaryService(BASE_URL, TOKEN, 5001, restTemplate));

        assertTrue(thrown.getMessage().contains("dictionary.batch-size"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("5000"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("5001"), thrown.getMessage());
    }

    @Test
    void autowiredConstructor_batchSizeAboveTheDictionaryRequestCap_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> new DictionaryService(BASE_URL, TOKEN, 5000, 30000, 5001));
    }

    @Test
    void autowiredConstructor_batchSizeUnset_defaultsToTheDictionaryRequestCap() throws NoSuchMethodException {
        Value batchSize =
            DictionaryService.class.getConstructor(String.class, String.class, int.class, int.class, int.class).getParameters()[4]
                .getAnnotation(Value.class);

        assertEquals("${dictionary.batch-size:5000}", batchSize.value());
        assertEquals(5000, DictionaryService.DEFAULT_BATCH_SIZE);
    }

    @Test
    void getConcepts_defaultBatchSizeAndOneMorePath_postsTwoBatches() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, DictionaryService.DEFAULT_BATCH_SIZE, restTemplate);
        List<String> conceptPaths = paths(5001);
        stubEchoingDictionary(EXPORT_URL);

        List<Concept> concepts = dictionaryService.getConcepts(conceptPaths);

        verify(restTemplate, times(2))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), requestCaptor.capture(), eq(ConceptExportResponse.class));
        assertEquals(
            List.of(5000, 1), requestCaptor.getAllValues().stream().map(request -> request.getBody().conceptPaths().size()).toList()
        );
        assertEquals(conceptPaths, concepts.stream().map(Concept::conceptPath).toList());
    }

    @Test
    void getConcepts_batchSizeAtTheDictionaryRequestCap_postsOneBatch() {
        DictionaryService dictionaryService = new DictionaryService(BASE_URL, TOKEN, 5000, restTemplate);
        stubEchoingDictionary(EXPORT_URL);

        assertEquals(5000, dictionaryService.getConcepts(paths(5000)).size());
        verify(restTemplate, times(1))
            .exchange(eq(EXPORT_URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(ConceptExportResponse.class));
    }
}
