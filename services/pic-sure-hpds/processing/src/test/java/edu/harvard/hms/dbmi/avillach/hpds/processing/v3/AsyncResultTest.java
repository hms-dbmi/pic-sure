package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.Concept;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryService;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryUnavailableException;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.PfbWriter;
import org.apache.avro.file.DataFileReader;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AsyncResultTest {

    private static final String AGE_PATH = "\\demographics\\age\\";

    @Mock
    private HpdsV3Processor processor;

    @Mock
    private DictionaryService dictionaryService;

    @TempDir
    private Path tempDir;

    private Query pfbQuery() {
        return new Query(List.of(AGE_PATH), List.of(), null, List.of(), ResultType.DATAFRAME_PFB, null, UUID.randomUUID());
    }

    private AsyncResult pfbResult(Query query, File avroFile) {
        when(processor.getHeaderRow(query)).thenReturn(new String[] {"patient_id", AGE_PATH});
        PfbWriter writer = new PfbWriter(avroFile, query.id().toString(), dictionaryService);
        return new AsyncResult(query, processor, writer).setStatus(AsyncResult.Status.PENDING).setId(query.id().toString());
    }

    private void givenProcessorWrites(Query query, AsyncResult result, List<List<List<String>>> rows) {
        doAnswer(invocation -> {
            if (!rows.isEmpty()) {
                result.appendMultiValueResults(rows);
            }
            result.closeWriter();
            return null;
        }).when(processor).runQuery(query, result);
    }

    @Test
    void run_dictionaryFails_endsInErrorBeforeTheProcessorRunsAndWritesNoAvro() {
        File avroFile = tempDir.resolve("result.avro").toFile();
        Query query = pfbQuery();
        AsyncResult result = pfbResult(query, avroFile);
        when(dictionaryService.getConcepts(List.of(AGE_PATH))).thenThrow(new DictionaryUnavailableException("dictionary is down"));

        result.run();

        assertEquals(AsyncResult.Status.ERROR, result.getStatus());
        verify(processor, never()).runQuery(any(), any());
        assertTrue(!avroFile.exists() || avroFile.length() == 0);
    }

    @Test
    void run_dictionaryAnswers_isAskedBeforeTheProcessorRunsAndEndsInSuccess() throws IOException {
        File avroFile = tempDir.resolve("result.avro").toFile();
        Query query = pfbQuery();
        AsyncResult result = pfbResult(query, avroFile);
        when(dictionaryService.getConcepts(List.of(AGE_PATH))).thenReturn(List.of());
        givenProcessorWrites(query, result, List.of(List.of(List.of("1"), List.of("42"))));

        result.run();

        assertEquals(AsyncResult.Status.SUCCESS, result.getStatus());
        InOrder order = inOrder(dictionaryService, processor);
        order.verify(dictionaryService).getConcepts(List.of(AGE_PATH));
        order.verify(processor).runQuery(query, result);
        verify(dictionaryService, times(1)).getConcepts(any());
        assertEquals(List.of("1"), patientIds(avroFile));
    }

    @Test
    void run_emptyCohort_writesThePfbWithItsDataDictionary() throws IOException {
        File avroFile = tempDir.resolve("result.avro").toFile();
        Query query = pfbQuery();
        AsyncResult result = pfbResult(query, avroFile);
        when(dictionaryService.getConcepts(List.of(AGE_PATH)))
            .thenReturn(List.of(new Concept(AGE_PATH, "age", "Age", "demographics", "Age in years", null)));
        givenProcessorWrites(query, result, List.of());

        result.run();

        assertEquals(AsyncResult.Status.SUCCESS, result.getStatus());
        verify(dictionaryService, times(1)).getConcepts(any());
        assertEquals(List.of(), patientIds(avroFile));
        GenericRecord dictionaryRow = dictionaryRows(avroFile).getFirst();
        assertEquals(AGE_PATH, dictionaryRow.get("concept_path").toString());
        assertEquals("Age", dictionaryRow.get("display").toString());
    }

    private static List<GenericRecord> entities(File file) throws IOException {
        List<GenericRecord> entities = new ArrayList<>();
        try (DataFileReader<GenericRecord> reader = new DataFileReader<>(file, new GenericDatumReader<>())) {
            reader.forEach(entities::add);
        }
        return entities;
    }

    private static List<String> patientIds(File file) throws IOException {
        return entities(file).stream().filter(entity -> entity.get("name").toString().startsWith("pic_sure_patients_"))
            .map(entity -> ((GenericRecord) entity.get("object")).get("patient_id").toString()).toList();
    }

    private static List<GenericRecord> dictionaryRows(File file) throws IOException {
        return entities(file).stream().filter(entity -> entity.get("name").toString().startsWith("pic_sure_data_dictionary_"))
            .map(entity -> (GenericRecord) entity.get("object")).toList();
    }
}
