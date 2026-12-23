package edu.harvard.hms.dbmi.avillach.mcp.tool;

import static io.swagger.v3.oas.annotations.media.Schema.RequiredMode.NOT_REQUIRED;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/** @param genes one entry for each name searched, in the order asked */
public record GeneSearchResult(List<Match> genes) {

    /**
     * @param search the name searched
     * @param gene the gene of that name as the data spells it, or null, which leaves it out of the result, when the data holds none
     * @param similar other gene names that contain the searched text, shortest first
     * @param similarOmitted how many more there are than {@code similar} lists
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Match(
        String search, @Schema(requiredMode = NOT_REQUIRED, description = "Left out when the data has no gene of that name") String gene,
        List<String> similar, int similarOmitted
    ) {
    }
}
