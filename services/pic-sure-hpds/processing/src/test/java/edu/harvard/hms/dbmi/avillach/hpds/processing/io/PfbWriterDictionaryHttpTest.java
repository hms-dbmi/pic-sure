package edu.harvard.hms.dbmi.avillach.hpds.processing.io;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryService;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryUnavailableException;
import org.apache.avro.Schema;
import org.apache.avro.file.DataFileReader;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes a PFB export through a real {@link DictionaryService} that calls a local HTTP server, so the JSON the dictionary answers with is
 * read the way a deployment reads it. A dictionary that is not configured to export {@code drs_uri} still gives a complete export, with the
 * display and dataset of every concept and an empty {@code drs_uri} list. Every other failure of the dictionary call fails the export and
 * leaves no Avro content, including an error status whose body names {@code drs_uri} as unserved.
 */
class PfbWriterDictionaryHttpTest {

    private static final String QUERY_ID = "0b6c4f8a-1111-2222-3333-444455556666";
    private static final String DICTIONARY_NODE = "pic_sure_data_dictionary_0b6c4f8a_1111_2222_3333_444455556666";
    private static final String TOKEN = "shared-secret";
    private static final String AGE_PATH = "\\demographics\\age\\";
    private static final String STROKE_PATH = "\\phs123\\stroke\\";
    private static final String[] HEADER = {"patient_id", AGE_PATH, STROKE_PATH};
    private static final String AGE_WITHOUT_DRS_URI = """
        {"conceptPath":"\\\\demographics\\\\age\\\\","display":"Age","dataset":"demographics","description":"patient age","meta":{}}""";
    private static final String STROKE_WITHOUT_DRS_URI = """
        {"conceptPath":"\\\\phs123\\\\stroke\\\\","display":"Stroke","dataset":"phs123","description":"history of stroke","meta":{}}""";
    private static final String AGE_WITH_DRS_URI = """
        {"conceptPath":"\\\\demographics\\\\age\\\\","display":"Age","dataset":"demographics","description":"patient age",\
        "meta":{"drs_uri":"[\\"drs://dg.4503:dg.4503/aaa\\", \\"drs://dg.4503:dg.4503/bbb\\"]"}}""";
    private static final String DRS_URI_UNSERVED =
        "{\"concepts\":[" + AGE_WITHOUT_DRS_URI + "," + STROKE_WITHOUT_DRS_URI + "],\"unservedMetaKeys\":[\"drs_uri\"]}";
    private static final String DRS_URI_SERVED =
        "{\"concepts\":[" + AGE_WITH_DRS_URI + "," + STROKE_WITHOUT_DRS_URI + "],\"unservedMetaKeys\":[]}";

    @TempDir
    Path tempDir;

    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private final Logger dictionaryLogger = (Logger) LoggerFactory.getLogger(DictionaryService.class);
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> requestTokens = new CopyOnWriteArrayList<>();
    private final CountDownLatch releaseStalledResponses = new CountDownLatch(1);

    private HttpServer dictionary;
    private File avroFile;

    @BeforeEach
    void startDictionary() throws IOException {
        dictionary = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        dictionary.start();
        avroFile = tempDir.resolve("result.avro").toFile();
        logAppender.start();
        dictionaryLogger.addAppender(logAppender);
    }

    @AfterEach
    void stopDictionary() {
        dictionaryLogger.detachAppender(logAppender);
        releaseStalledResponses.countDown();
        dictionary.stop(0);
    }

    private void dictionaryAnswers(int status, String body) {
        dictionary.createContext("/internal/concepts/export-metadata", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            requestTokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-PIC-SURE-INTERNAL-TOKEN")));
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (response.length == 0) {
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
            exchange.close();
        });
    }

    private String dictionaryUrl() {
        return "http://127.0.0.1:" + dictionary.getAddress().getPort();
    }

    private PfbWriter writerCalling(String dictionaryUrl, String token, int batchSize) {
        PfbWriter writer = new PfbWriter(avroFile, QUERY_ID, new DictionaryService(dictionaryUrl, token, 2000, 500, batchSize));
        writer.writeHeader(HEADER);
        return writer;
    }

    private PfbWriter writer() {
        return writerCalling(dictionaryUrl(), TOKEN, 1000);
    }

    private List<String> warnings() {
        return logAppender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private Map<String, GenericRecord> dictionaryRows() throws IOException {
        Map<String, GenericRecord> rows = new LinkedHashMap<>();
        try (DataFileReader<GenericRecord> reader = new DataFileReader<>(avroFile, new GenericDatumReader<>())) {
            for (GenericRecord entity : reader) {
                if (DICTIONARY_NODE.equals(entity.get("name").toString())) {
                    rows.put(entity.get("id").toString(), (GenericRecord) entity.get("object"));
                }
            }
        }
        return rows;
    }

    private long patientRowCount() throws IOException {
        long count = 0;
        try (DataFileReader<GenericRecord> reader = new DataFileReader<>(avroFile, new GenericDatumReader<>())) {
            for (GenericRecord entity : reader) {
                if (entity.get("name").toString().startsWith("pic_sure_patients_")) {
                    count++;
                }
            }
        }
        return count;
    }

    private static String text(GenericRecord row, String field) {
        return Objects.toString(row.get(field), null);
    }

    private static List<String> strings(Object avroArray) {
        return ((List<?>) avroArray).stream().map(Object::toString).toList();
    }

    private void assertExportFailsWithoutAvroContent(PfbWriter writer) {
        assertThrows(DictionaryUnavailableException.class, writer::close);
        assertTrue(!avroFile.exists() || avroFile.length() == 0, "expected no Avro content but found " + avroFile.length() + " bytes");
        assertEquals(List.of(), warnings());
    }

    @Test
    void dictionaryNotConfiguredToExportDrsUri_exportSucceedsWithDisplayAndDatasetAndEmptyDrsUris() throws IOException {
        dictionaryAnswers(200, DRS_URI_UNSERVED);
        PfbWriter writer = writer();

        writer.writeMultiValueEntity(List.of(List.of(List.of("123"), List.of("80"), List.of("Y"))));
        writer.writeMultiValueEntity(List.of(List.of(List.of("456"), List.of("70"), List.of("N"))));
        writer.close();

        Map<String, GenericRecord> rows = dictionaryRows();
        assertEquals(List.of("_demographics_age_", "_phs123_stroke_"), List.copyOf(rows.keySet()));
        GenericRecord ageRow = rows.get("_demographics_age_");
        assertEquals(AGE_PATH, text(ageRow, "concept_path"));
        assertEquals("Age", text(ageRow, "display"));
        assertEquals("demographics", text(ageRow, "dataset"));
        assertEquals("patient age", text(ageRow, "description"));
        GenericRecord strokeRow = rows.get("_phs123_stroke_");
        assertEquals("Stroke", text(strokeRow, "display"));
        assertEquals("phs123", text(strokeRow, "dataset"));
        assertEquals("history of stroke", text(strokeRow, "description"));
        for (GenericRecord row : rows.values()) {
            assertEquals(Schema.Type.ARRAY, row.getSchema().getField("drs_uri").schema().getType());
            assertEquals(List.of(), strings(row.get("drs_uri")));
        }
        assertEquals(2, patientRowCount());
        assertEquals(1, requestBodies.size());
        assertTrue(requestBodies.getFirst().contains("\"metaKeys\":[\"drs_uri\"]"), requestBodies.getFirst());
        assertEquals(List.of(TOKEN), requestTokens);
    }

    @Test
    void dictionaryNotConfiguredToExportDrsUri_logsOneWarningForTheExportHoweverManyBatches() throws IOException {
        dictionaryAnswers(200, DRS_URI_UNSERVED);
        PfbWriter writer = writerCalling(dictionaryUrl(), TOKEN, 1);

        writer.writeMultiValueEntity(List.of(List.of(List.of("123"), List.of("80"), List.of("Y"))));
        writer.writeMultiValueEntity(List.of(List.of(List.of("456"), List.of("70"), List.of("N"))));
        writer.close();

        assertEquals(2, requestBodies.size());
        assertEquals(1, warnings().size(), warnings().toString());
        String warning = warnings().getFirst();
        assertTrue(warning.contains("not configured to export drs_uri"), warning);
        assertTrue(warning.contains("metadata.internal_export_keys"), warning);
        assertFalse(warning.contains(TOKEN), warning);
        assertFalse(warning.contains(dictionaryUrl()), warning);
        assertEquals("Age", text(dictionaryRows().get("_demographics_age_"), "display"));
    }

    @Test
    void dictionaryConfiguredToExportDrsUri_fillsDrsUrisAndLogsNoWarning() throws IOException {
        dictionaryAnswers(200, DRS_URI_SERVED);
        PfbWriter writer = writer();

        writer.writeMultiValueEntity(List.of(List.of(List.of("123"), List.of("80"), List.of("Y"))));
        writer.close();

        Map<String, GenericRecord> rows = dictionaryRows();
        assertEquals(
            List.of("drs://dg.4503:dg.4503/aaa", "drs://dg.4503:dg.4503/bbb"), strings(rows.get("_demographics_age_").get("drs_uri"))
        );
        assertEquals("Age", text(rows.get("_demographics_age_"), "display"));
        assertEquals("demographics", text(rows.get("_demographics_age_"), "dataset"));
        assertEquals(List.of(), strings(rows.get("_phs123_stroke_").get("drs_uri")));
        assertEquals("Stroke", text(rows.get("_phs123_stroke_"), "display"));
        assertEquals(List.of(), warnings());
    }

    @ParameterizedTest(name = "status {0} with a body that names drs_uri as unserved fails the export")
    @ValueSource(ints = {400, 401, 403, 404, 500, 503})
    void errorStatus_failsTheExportEvenWhenTheBodyNamesDrsUriAsUnserved(int status) {
        dictionaryAnswers(status, DRS_URI_UNSERVED);

        assertExportFailsWithoutAvroContent(writer());

        assertEquals(1, requestBodies.size());
    }

    @ParameterizedTest(name = "a 200 answer of {0} fails the export")
    @ValueSource(
        strings = {"", "not json", "[]", "{}", "null", "{\"concepts\":[]}", "{\"unservedMetaKeys\":[\"drs_uri\"]}",
            "{\"concepts\":null,\"unservedMetaKeys\":[\"drs_uri\"]}", "{\"concepts\":[],\"unservedMetaKeys\":null}",
            "{\"concepts\":[],\"unservedMetaKeys\":\"drs_uri\"}", "{\"concepts\":[],\"unservedMetaKeys\":[\"drs_uri\"]"}
    )
    void unreadableBody_failsTheExport(String body) {
        dictionaryAnswers(200, body);

        assertExportFailsWithoutAvroContent(writer());

        assertEquals(1, requestBodies.size());
    }

    @Test
    void dictionaryUnreachable_failsTheExport() {
        String urlOfStoppedDictionary = dictionaryUrl();
        dictionary.stop(0);

        assertExportFailsWithoutAvroContent(writerCalling(urlOfStoppedDictionary, TOKEN, 1000));
    }

    @Test
    void dictionaryDoesNotAnswerInTime_failsTheExport() {
        dictionary.createContext("/internal/concepts/export-metadata", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                releaseStalledResponses.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });

        assertExportFailsWithoutAvroContent(writer());

        assertEquals(1, requestBodies.size());
    }

    @ParameterizedTest(name = "dictionary.url [{0}] fails the export without a call")
    @ValueSource(strings = {"", "   "})
    void noDictionaryUrl_failsTheExportWithoutACall(String dictionaryUrl) {
        dictionaryAnswers(200, DRS_URI_UNSERVED);

        assertExportFailsWithoutAvroContent(writerCalling(dictionaryUrl, TOKEN, 1000));

        assertEquals(List.of(), requestBodies);
    }

    @ParameterizedTest(name = "picsure.internal.token [{0}] fails the export without a call")
    @ValueSource(strings = {"", "   "})
    void noInternalToken_failsTheExportWithoutACall(String token) {
        dictionaryAnswers(200, DRS_URI_UNSERVED);

        assertExportFailsWithoutAvroContent(writerCalling(dictionaryUrl(), token, 1000));

        assertEquals(List.of(), requestBodies);
    }
}
