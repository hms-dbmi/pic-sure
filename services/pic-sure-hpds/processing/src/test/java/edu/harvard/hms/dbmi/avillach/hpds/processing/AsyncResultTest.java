package edu.harvard.hms.dbmi.avillach.hpds.processing;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.Query;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryService;
import edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary.DictionaryUnavailableException;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.PfbWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AsyncResultTest {

    private static final String AGE_PATH = "\\demographics\\age\\";

    @Mock
    private HpdsProcessor processor;

    @Mock
    private DictionaryService dictionaryService;

    @TempDir
    private Path tempDir;

    private Query pfbQuery() {
        Query query = new Query();
        query.setFields(List.of(AGE_PATH));
        query.setExpectedResultType(ResultType.DATAFRAME_PFB);
        return query;
    }

    private AsyncResult pfbResult(Query query, File avroFile) {
        when(processor.getHeaderRow(query)).thenReturn(new String[] {"patient_id", AGE_PATH});
        String queryId = UUID.randomUUID().toString();
        return new AsyncResult(query, processor, new PfbWriter(avroFile, queryId, dictionaryService)).setStatus(AsyncResult.Status.PENDING)
            .setId(queryId);
    }

    @Test
    void run_dictionaryFails_endsInErrorBeforeTheProcessorRunsAndWritesNoAvro() {
        File avroFile = tempDir.resolve("result.avro").toFile();
        AsyncResult result = pfbResult(pfbQuery(), avroFile);
        when(dictionaryService.getConcepts(List.of(AGE_PATH))).thenThrow(new DictionaryUnavailableException("dictionary is down"));

        result.run();

        assertEquals(AsyncResult.Status.ERROR, result.getStatus());
        verify(processor, never()).runQuery(any(), any());
        assertTrue(!avroFile.exists() || avroFile.length() == 0);
    }

    @Test
    void run_dictionaryAnswers_isAskedBeforeTheProcessorRunsAndEndsInSuccess() {
        File avroFile = tempDir.resolve("result.avro").toFile();
        Query query = pfbQuery();
        AsyncResult result = pfbResult(query, avroFile);
        when(dictionaryService.getConcepts(List.of(AGE_PATH))).thenReturn(List.of());
        doAnswer(invocation -> {
            result.closeWriter();
            return null;
        }).when(processor).runQuery(query, result);

        result.run();

        assertEquals(AsyncResult.Status.SUCCESS, result.getStatus());
        InOrder order = inOrder(dictionaryService, processor);
        order.verify(dictionaryService).getConcepts(List.of(AGE_PATH));
        order.verify(processor).runQuery(query, result);
        assertTrue(avroFile.length() > 0);
    }
}
