package edu.harvard.hms.dbmi.avillach.hpds.processing;

import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.ColumnMeta;
import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.SummaryColumnMeta;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.CsvWriter;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.ResultWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ResultStoreStreamTest {

    private static final String[] HEADER = {"Patient ID", "\\demographics\\sex\\", "\\demographics\\age\\"};

    @TempDir
    private Path tempDir;

    private ResultStoreStream csvStream(File file) throws IOException {
        return new ResultStoreStream(HEADER, new CsvWriter(file));
    }

    private ResultStore resultStore(int patients) throws Exception {
        ColumnMeta sex = new ColumnMeta().setName("sex").setCategorical(true).setWidthInBytes(6);
        ColumnMeta age = new ColumnMeta().setName("age").setCategorical(false).setWidthInBytes(Double.BYTES);
        TreeSet<Integer> ids = new TreeSet<>();
        IntStream.rangeClosed(1, patients).forEach(ids::add);
        ResultStore store = new ResultStore("test", List.of(new SummaryColumnMeta(sex), new SummaryColumnMeta(age)), ids);
        for (int row = 0; row < patients; row++) {
            store.writeField(1, row, (row % 2 == 0 ? "female" : "male").getBytes(StandardCharsets.UTF_8));
            store.writeField(2, row, ByteBuffer.allocate(Double.BYTES).putDouble(20 + row).array());
        }
        return store;
    }

    private List<String> lines(File file) throws IOException {
        return Files.readAllLines(file.toPath());
    }

    @Test
    void appendResultStore_rowsSpanSeveralBatches_writesEveryRowInOrderAndCountsThem() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);

        stream.appendResultStore(resultStore(150));
        stream.closeWriter();

        assertEquals(150, stream.getNumRows());
        List<String> lines = lines(file);
        assertEquals(151, lines.size());
        assertEquals(String.join(",", HEADER), lines.get(0));
        assertEquals("1,female,20.0", lines.get(1));
        assertEquals("100,male,119.0", lines.get(100));
        assertEquals("101,female,120.0", lines.get(101));
        assertEquals("150,male,169.0", lines.get(150));
    }

    @Test
    void appendResults_andMultiValueResults_writeThroughWithoutChangingTheRowCount() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);

        stream.appendResults(List.<String[]>of(new String[] {"7", "male", "33.0"}));
        stream.appendMultiValueResults(List.of(List.of(List.of("8"), List.of("female", "male"), List.of("41.0"))));
        stream.closeWriter();

        assertEquals(0, stream.getNumRows());
        assertEquals(List.of(String.join(",", HEADER), "7,male,33.0", "8,female\tmale,41.0"), lines(file));
    }

    @Test
    void prepareAndFill_preparesTheWriterBeforeTheFillRunsAndReturnsTheRowCount() throws Exception {
        ResultWriter writer = mock(ResultWriter.class);
        ResultStoreStream stream = new ResultStoreStream(HEADER, writer);
        ResultStore store = resultStore(3);

        int rows = stream.prepareAndFill(() -> stream.appendResultStore(store), System.currentTimeMillis());

        assertEquals(3, rows);
        InOrder order = inOrder(writer);
        order.verify(writer).writeHeader(HEADER);
        order.verify(writer).prepare();
        order.verify(writer).writeEntity(anyCollection());
    }

    @Test
    void prepareAndFill_writerWithoutPreparation_runsTheFill() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);

        int rows = stream.prepareAndFill(
            () -> stream.appendResults(List.<String[]>of(new String[] {"9", "female", "50.0"})), System.currentTimeMillis()
        );
        stream.closeWriter();

        assertEquals(0, rows);
        assertEquals(List.of(String.join(",", HEADER), "9,female,50.0"), lines(file));
    }

    @Test
    void read_afterOpen_returnsTheFileBytesThenStaysAtEndOfStream() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);
        stream.appendResultStore(resultStore(2));
        stream.closeWriter();

        stream.open();
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        for (int b = stream.read(); b != -1; b = stream.read()) {
            read.write(b);
        }

        assertEquals(-1, stream.read());
        assertEquals(Files.readString(file.toPath()), read.toString(StandardCharsets.UTF_8));
        assertEquals(file.length(), stream.estimatedSize());
    }

    @Test
    void close_afterOpen_closesTheUnderlyingFile() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);
        stream.closeWriter();
        stream.open();

        stream.close();

        assertThrows(IOException.class, stream::read);
    }

    @Test
    void open_fileMissing_throwsNamingTheFile() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);
        stream.closeWriter();
        Files.delete(file.toPath());

        RuntimeException thrown = assertThrows(RuntimeException.class, stream::open);

        assertEquals("temp file for result not found : " + file.getAbsolutePath(), thrown.getMessage());
    }

    @Test
    void fileAccessors_reportTheWritersFile() throws Exception {
        File file = tempDir.resolve("result.csv").toFile();
        ResultStoreStream stream = csvStream(file);

        assertEquals(file, stream.getFile());
        assertEquals(file.toPath().toAbsolutePath(), stream.getTempFilePath());
    }

    @Test
    void closeWriter_andAbandonWriter_delegateToTheWriter() throws Exception {
        ResultWriter writer = mock(ResultWriter.class);
        ResultStoreStream stream = new ResultStoreStream(HEADER, writer);

        stream.closeWriter();
        stream.abandonWriter();

        verify(writer).close();
        verify(writer).abandon();
    }
}
