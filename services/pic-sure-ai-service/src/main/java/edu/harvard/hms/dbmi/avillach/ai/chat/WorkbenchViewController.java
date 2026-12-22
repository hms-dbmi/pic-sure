package edu.harvard.hms.dbmi.avillach.ai.chat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * {@code GET /ai/workbench/view/{viewRef}}: what one cell produced, as {@code {"items": [...]}} (see {@link ViewRenderer} for the item
 * kinds). A reference that does not exist, belongs to another caller, was evicted, or whose session ended answers 404, so the three cannot
 * be told apart. Exists only with the workbench on, like the chat endpoint. The body is JSON the browser inserts as text; nothing is ever
 * served as HTML, and the response may not be cached or sniffed.
 */
@Tag(name = "AI workbench views", description = "Tables, figures and text a workbench cell produced")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchViewController {

    private final ViewSink views;
    private final ViewRenderer renderer;

    public WorkbenchViewController(ViewSink views, ViewRenderer renderer) {
        this.views = views;
        this.renderer = renderer;
    }

    @Operation(summary = "Fetch the output of a workbench cell by its reference")
    @ApiResponse(responseCode = "200", description = "The items the cell produced, in order, each a text, table, figure, error or withheld")
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege")
    @ApiResponse(responseCode = "404", description = "No such view for this caller: unknown, someone else's, evicted, or its session ended")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.view")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @GetMapping(value = "/workbench/view/{viewRef}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CellOutput> view(@PathVariable String viewRef, CallerContext caller) {
        return views.get(caller.owner(), viewRef)
            .map(
                view -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.APPLICATION_JSON).body(renderer.render(view))
            ).orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }
}
