package edu.harvard.dbmi.avillach.dictionary.concept.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import edu.harvard.dbmi.avillach.dictionary.dataset.Dataset;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Schema(
    description = "A table of related columns, matched row by row, such as medications with drug, dose and status. This is the light form: the columns are on the table details endpoint."
)
public record TableConcept(
    @Schema(
        description = "Full path of the table, backslash delimited. Together with dataset it identifies the table.",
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
        description = "Ref of the dataset the table belongs to. For a dbGaP study this is its accession.", example = "phs000007",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) String dataset,

    @Schema(
        description = "Longer text describing the table. Null when the dictionary holds none.",
        example = "Prescriptions recorded at each exam"
    ) String description,

    @Schema(
        description = "False when the table must not be offered as a query filter, for example a stigmatizing table.",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) boolean allowFiltering,

    @Schema(description = "Abbreviation of the dataset the table belongs to.", example = "FHS") String studyAcronym,

    @Schema(
        description = "Names of the columns that match the search, in column order. Set only by concept search when it has search text. Null elsewhere.",
        example = "[\"dose_mg\"]"
    ) @Nullable List<String> matchedColumns,

    @Schema(
        description = "Table metadata from the dictionary. The keys vary by dataset. The bulk detail and dump endpoints rewrite each key as capitalized words. Null on the search and tree endpoints."
    ) @Nullable Map<String, String> meta,

    @Schema(description = "Child concepts. A table has none, so this is null or empty.") @Nullable List<Concept> children,

    @Schema(
        description = "The concept at the first two segments of the table's path. Set only by the single-concept detail endpoint when extra details are enabled. Null elsewhere."
    ) @Nullable Concept table,

    @Schema(
        description = "The dataset the table belongs to, with its metadata. Set only by the single-concept detail endpoint when extra details are enabled. Null elsewhere."
    ) @Nullable Dataset study
) implements Concept {

    public TableConcept(
        String conceptPath, String name, String display, String dataset, String description, boolean allowFiltering, String studyAcronym,
        @Nullable Map<String, String> meta
    ) {
        this(conceptPath, name, display, dataset, description, allowFiltering, studyAcronym, null, meta, null, null, null);
    }

    public TableConcept(TableConcept core, Map<String, String> meta) {
        this(
            core.conceptPath, core.name, core.display, core.dataset, core.description, core.allowFiltering, core.studyAcronym,
            core.matchedColumns, meta, core.children, core.table, core.study
        );
    }

    @Schema(description = "Which kind of concept this is. Always Table for this shape.", requiredMode = Schema.RequiredMode.REQUIRED)
    @JsonProperty("type")
    @Override
    public ConceptType type() {
        return ConceptType.Table;
    }

    public TableConcept withMatchedColumns(List<String> matchedColumns) {
        return new TableConcept(
            conceptPath, name, display, dataset, description, allowFiltering, studyAcronym, matchedColumns, meta, children, table, study
        );
    }

    @Override
    public TableConcept withChildren(List<Concept> children) {
        return new TableConcept(
            conceptPath, name, display, dataset, description, allowFiltering, studyAcronym, matchedColumns, meta, children, table, study
        );
    }

    @Override
    public Concept withTable(Concept table) {
        return new TableConcept(
            conceptPath, name, display, dataset, description, allowFiltering, studyAcronym, matchedColumns, meta, children, table, study
        );
    }

    @Override
    public Concept withStudy(Dataset study) {
        return new TableConcept(
            conceptPath, name, display, dataset, description, allowFiltering, studyAcronym, matchedColumns, meta, children, table, study
        );
    }

    @Override
    public boolean equals(Object object) {
        return conceptEquals(object);
    }

    @Override
    public int hashCode() {
        return Objects.hash(conceptPath, dataset);
    }
}
