package edu.harvard.dbmi.avillach.dictionary.table;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.Nullable;

import java.util.List;

@Schema(description = "One column of a table. A table filter names it in a where clause.")
public record TableColumn(
    @Schema(
        description = "Column name, as a table filter's where clause names it.", example = "dose_mg",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) String name,

    @Schema(
        description = "Name of the column shown to users.", example = "Dose (mg)", requiredMode = Schema.RequiredMode.REQUIRED
    ) String display,

    @Schema(
        description = "Longer text describing the column. Null when the dictionary holds none.", example = "Prescribed dose in milligrams"
    ) @Nullable String description,

    @Schema(
        description = "The column's type, which decides how a where clause can filter it.", example = "numeric",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) ColumnType type,

    @Schema(
        description = "True when the column can be null, so a where clause can check it with isNull.",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) boolean nullable,

    @Schema(
        description = "Distinct values of a string column. Null for other types.", example = "[\"metformin\", \"lisinopril\"]"
    ) @Nullable List<String> values,

    @Schema(description = "Smallest value of a numeric column. Null for other types.", example = "10.0") @Nullable Double min,

    @Schema(description = "Largest value of a numeric column. Null for other types.", example = "1000.0") @Nullable Double max
) {
}
