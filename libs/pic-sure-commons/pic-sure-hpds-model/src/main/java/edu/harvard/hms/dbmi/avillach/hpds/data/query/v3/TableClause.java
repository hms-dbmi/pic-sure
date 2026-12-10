package edu.harvard.hms.dbmi.avillach.hpds.data.query.v3;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Set;

@Schema(description = "A condition on one column. Set exactly one of `values`, `min`/`max`, `minDate`/`maxDate` or `isNull`.")
public record TableClause(
    @Schema(description = "The column name.", example = "drug", requiredMode = Schema.RequiredMode.REQUIRED) String column,
    @Schema(
        description = "Values the column must equal. Boolean columns use `true` or `false`.", example = "[\"metformin\"]",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED
    ) Set<String> values,
    @Schema(description = "Minimum value of a numeric column.", example = "10", requiredMode = Schema.RequiredMode.NOT_REQUIRED) Double min,
    @Schema(description = "Maximum value of a numeric column.", example = "50", requiredMode = Schema.RequiredMode.NOT_REQUIRED) Double max,
    @JsonProperty("isNull") @Schema(
        description = "True matches rows where the column is null, false rows where it is not null.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED
    ) Boolean isNull,
    @Schema(
        description = "Earliest value of a timestamp column, inclusive: an ISO 8601 timestamp with an offset.",
        example = "2020-01-01T00:00:00Z", requiredMode = Schema.RequiredMode.NOT_REQUIRED
    ) String minDate,
    @Schema(
        description = "Latest value of a timestamp column, inclusive: an ISO 8601 timestamp with an offset.",
        example = "2020-12-31T23:59:59Z", requiredMode = Schema.RequiredMode.NOT_REQUIRED
    ) String maxDate
) {

    public TableClause(String column, Set<String> values, Double min, Double max, Boolean isNull) {
        this(column, values, min, max, isNull, null, null);
    }
}
