package edu.harvard.dbmi.avillach.dictionary.concept.model;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The answer of the internal export metadata lookup: the concepts found, and the requested metadata keys this deployment does not export.
 * Naming those keys lets the caller tell a key the deployment leaves out from a key no concept has a value for.
 *
 * @param concepts one row per concept found, each holding only the requested metadata keys the deployment exports
 * @param unservedMetaKeys the requested metadata keys that {@code metadata.internal_export_keys} does not list, in request order without
 *        repeats. No row holds a value for them. Empty when every requested key was served.
 */
@Schema(description = "The concepts an export asked about, and the requested metadata keys the deployment does not export.")
public record ConceptExportResponse(
    @Schema(
        description = "One row per concept found. A path that matches no concept has no row.", requiredMode = Schema.RequiredMode.REQUIRED
    ) List<ConceptExportMetadata> concepts,
    @Schema(
        description = "The requested metadata keys the deployment does not allow for export. No row holds a value for them. Empty when "
            + "every requested key was served.",
        example = "[\"drs_uri\"]", requiredMode = Schema.RequiredMode.REQUIRED
    ) List<String> unservedMetaKeys
) {
}
