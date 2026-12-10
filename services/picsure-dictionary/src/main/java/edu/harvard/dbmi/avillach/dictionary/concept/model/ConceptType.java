package edu.harvard.dbmi.avillach.dictionary.concept.model;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.util.StringUtils;

@Schema(description = "Whether a concept's values are categories or numbers, or the concept is a table of columns.")
public enum ConceptType {
    /**
     * i.e. Eye color: brown, blue, hazel, etc.
     */
    @Schema(description = "The value is one of a fixed set of categories, such as sex or a diagnosis code.")
    Categorical,

    /**
     * i.e. Age: 0 - 150 Also known as numeric (to me)
     */
    @Schema(description = "The value is a number within a range, such as age.")
    Continuous,

    /**
     * A table of related columns, matched row by row. Its columns are in the table details endpoint, not on the concept.
     */
    @Schema(description = "A table of related columns, such as medications with drug, dose and status, matched row by row.")
    Table;

    public static ConceptType toConcept(String in) {
        return switch (StringUtils.capitalize(in)) {
            case "Continuous" -> Continuous;
            case "Table" -> Table;
            default -> Categorical;
        };
    }

}
