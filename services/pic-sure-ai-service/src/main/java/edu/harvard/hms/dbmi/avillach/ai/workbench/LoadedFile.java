package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * What a session knows about a file it has loaded: names and a count only, never a value.
 *
 * @param columns the header's column names, in file order
 * @param rows the data rows without the header, or -1 when the loader did not say
 */
public record LoadedFile(List<String> columns, long rows) {

    public LoadedFile {
        columns = List.copyOf(columns);
    }
}
