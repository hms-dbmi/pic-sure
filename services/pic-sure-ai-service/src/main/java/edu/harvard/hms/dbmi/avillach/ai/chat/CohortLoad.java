package edu.harvard.hms.dbmi.avillach.ai.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One cohort a workbench turn loaded, as the browser shows it ("Loaded 1,204 rows and 7 columns."). Both counts come from the loaded file,
 * never from anything the model wrote.
 *
 * @param rows the data rows, without the header
 * @param columns the header's column count
 */
@Schema(description = "A cohort the turn loaded into the analysis session: the counts of its rows and columns, never its values.")
public record CohortLoad(
    @Schema(description = "Data rows loaded, without the header.", example = "1204", minimum = "0") long rows,
    @Schema(description = "Columns in the loaded file's header.", example = "7", minimum = "0") int columns
) {
}
