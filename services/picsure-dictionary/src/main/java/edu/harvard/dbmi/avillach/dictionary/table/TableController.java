package edu.harvard.dbmi.avillach.dictionary.table;

import edu.harvard.dbmi.avillach.dictionary.concept.RawConceptPathBody;
import edu.harvard.dbmi.avillach.logging.AuditEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@Controller
@Tag(
    name = "Tables",
    description = "Look up a table's columns. Tables are found through concept search, where they appear as concepts of type Table."
)
public class TableController {

    private static final String DETAIL_DESCRIPTION = """
        Returns a table with every column a table filter can name in its `where`: each column's type, whether it can be \
        null, its values (string columns) or `min` and `max` (numeric columns), and its description. Concept search and \
        concept detail return the same table without its columns.

        **Body**: the table's concept path itself as the raw request body, not a JSON string, sent the same way as for \
        concept detail.

        Answers 404 when no concept has that path in that dataset, or the concept there is not a table.

            curl -X POST "https://<host>/picsure/dictionary/tables/detail/phs000007" \\
              -H "Authorization: Bearer $TOKEN" -H "Content-Type: text/plain" \\
              --data-binary '\\phs000007\\medications\\'
        """;

    private final TableService tableService;

    public TableController(TableService tableService) {
        this.tableService = tableService;
    }

    @Operation(summary = "A table and its columns", description = DETAIL_DESCRIPTION)
    @ApiResponse(responseCode = "200", description = "The table and its columns.")
    @ApiResponse(responseCode = "404", description = "No table at that path in that dataset.")
    @AuditEvent(type = "SEARCH", action = "table.detail")
    @PostMapping(path = "/tables/detail/{dataset}")
    public ResponseEntity<TableDetail> tableDetail(
        @Parameter(
            description = "The table's dataset: its `dataset` field, which is also the first segment of its path.", example = "phs000007"
        ) @PathVariable(name = "dataset") String dataset,
        @RawConceptPathBody(example = "\\phs000007\\medications\\") @RequestBody() String conceptPath
    ) {
        return tableService.tableDetail(dataset, conceptPath).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }
}
