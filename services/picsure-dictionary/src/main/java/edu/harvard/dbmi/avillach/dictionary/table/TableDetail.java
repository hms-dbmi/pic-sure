package edu.harvard.dbmi.avillach.dictionary.table;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Map;

@Schema(description = "A table with all its columns: what a client needs to build a table filter.")
public record TableDetail(
    @Schema(
        description = "Full path of the table, backslash delimited. A table filter names it in conceptPath.",
        example = "\\phs000007\\medications\\", requiredMode = Schema.RequiredMode.REQUIRED
    ) String conceptPath,

    @Schema(
        description = "Last segment of the concept path, the table's own identifier.", example = "medications",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) String name,

    @Schema(
        description = "Name of the table shown to users.", example = "Medications", requiredMode = Schema.RequiredMode.REQUIRED
    ) String display,

    @Schema(
        description = "Ref of the dataset the table belongs to.", example = "phs000007", requiredMode = Schema.RequiredMode.REQUIRED
    ) String dataset,

    @Schema(
        description = "Longer text describing the table. Null when the dictionary holds none.",
        example = "Prescriptions recorded at each exam"
    ) String description,

    @Schema(description = "Abbreviation of the dataset the table belongs to.", example = "FHS") String studyAcronym,

    @Schema(
        description = "False when the table must not be offered as a query filter, for example a stigmatizing table.",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) boolean allowFiltering,

    @Schema(
        description = "Table metadata from the dictionary, with keys rewritten as capitalized words, as on the concept detail endpoint.",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) Map<String, String> meta,

    @Schema(description = "The table's columns, in order.", requiredMode = Schema.RequiredMode.REQUIRED) List<TableColumn> columns
) {
}
