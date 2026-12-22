package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * The shape of the data a session has loaded. Deliberately has no field that can hold a cell value: names, types and a yes/no flag only.
 *
 * @param columns the loaded columns, in file order
 */
public record DataSchema(List<Column> columns) {

    public DataSchema {
        columns = List.copyOf(columns);
    }

    /**
     * @param name the column name
     * @param type the column's type, such as {@code int64} or {@code object}
     * @param multipleValues whether a cell holds more than one value; HPDS joins a person's values for one variable with a tab
     */
    public record Column(String name, String type, boolean multipleValues) {

        /** A column with at most one value in each cell. */
        public Column(String name, String type) {
            this(name, type, false);
        }
    }
}
