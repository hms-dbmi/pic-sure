package edu.harvard.dbmi.avillach.dictionary.table;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Locale;

@Schema(description = "A table column's type, which decides how a table filter's where clause can filter it.")
public enum ColumnType {
    @JsonProperty("string") @Schema(description = "Text. Filtered with values.")
    STRING,

    @JsonProperty("numeric") @Schema(description = "A number. Filtered with values for equality, or min and max for a range.")
    NUMERIC,

    @JsonProperty("boolean") @Schema(description = "True or false. Filtered with values of true or false.")
    BOOLEAN,

    @JsonProperty("timestamp") @Schema(description = "A date and time. Filtered with minDate and maxDate, as ISO 8601 timestamps.")
    TIMESTAMP;

    /** Reads the column_type the dictionary stores: string, numeric, boolean or timestamp. */
    public static ColumnType fromStored(String stored) {
        return valueOf(stored.toUpperCase(Locale.ROOT));
    }
}
