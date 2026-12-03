package edu.harvard.hms.dbmi.avillach.hpds.data.query.v3;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "How a phenotypic filter matches its concept path.")
public enum PhenotypicFilterType {
    @Schema(description = "Specifies that a filter will match if a concept path contains any value.")
    REQUIRED, @Schema(
        description = "Specifies that a filter will match if a concept path matches the values specified in the `PhenotypicFilter`."
    )
    FILTER, @Schema(
        description = "Specifies that a filter will match if the concept path contains any value for itself or any child concept paths."
    )
    ANY_RECORD_OF, @Schema(
        description = "Specifies that a filter will match patients with at least one row of the table at the concept path that matches `where`."
    )
    TABLE_FILTER
}
