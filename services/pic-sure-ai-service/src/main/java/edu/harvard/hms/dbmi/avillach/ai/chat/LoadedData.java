package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

/**
 * What a report says about a file the session loaded, from the service's own records and never from the model's words.
 *
 * @param file the file's name in the session
 * @param rows the data rows without the header, or -1 when the loader did not say
 * @param columns the header's column names, in file order
 * @param filters the query's filters in words, one line each ({@link FilterText}); empty when it had none
 */
record LoadedData(String file, long rows, List<String> columns, List<String> filters) {

    LoadedData {
        columns = List.copyOf(columns);
        filters = List.copyOf(filters);
    }
}
