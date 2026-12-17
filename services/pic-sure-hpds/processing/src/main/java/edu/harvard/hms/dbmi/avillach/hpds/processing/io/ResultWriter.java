package edu.harvard.hms.dbmi.avillach.hpds.processing.io;

import org.springframework.http.MediaType;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.List;

public interface ResultWriter {
    void writeHeader(String[] data);

    void writeEntity(Collection<String[]> data);

    void writeMultiValueEntity(Collection<List<List<String>>> data);

    File getFile();

    MediaType getResponseType();

    void close();

    /**
     * Does the work this writer needs before its first rows, so a failure surfaces when the job starts running rather than after its rows
     * are computed. A job calls it once, on its worker thread, before the processor runs. The default does nothing.
     */
    default void prepare() {}

    /**
     * Releases a writer whose result will never be read. Unlike {@link #close()}, the file it leaves behind does not have to be complete.
     * The default closes the writer.
     */
    default void abandon() {
        close();
    }
}
