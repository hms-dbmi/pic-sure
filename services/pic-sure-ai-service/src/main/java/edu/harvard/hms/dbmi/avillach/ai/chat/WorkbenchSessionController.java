package edu.harvard.hms.dbmi.avillach.ai.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * {@code DELETE /ai/workbench/session}: ends the caller's own analysis session, so its sandbox, loaded data and result views are gone. The
 * session is found from the token, never from the request: there is no body or parameter to name another owner. It answers 204 whether or
 * not a session existed, and also when the close failed, since the researcher can do nothing about that and the cause stays in the log. A
 * session is shared by all of the researcher's conversations, so every one of them loses its loaded data and its paper. Their messages and
 * the code the model wrote stay, and the next code that runs starts a new session. Exists only with the workbench on, like the chat
 * endpoint.
 */
@Tag(name = "AI workbench session", description = "End the caller's analysis session")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchSessionController {

    private static final Logger log = LoggerFactory.getLogger(WorkbenchSessionController.class);

    private final AnalysisWorkbench workbench;
    private final PaperStore papers;

    public WorkbenchSessionController(AnalysisWorkbench workbench, PaperStore papers) {
        this.workbench = workbench;
        this.papers = papers;
    }

    @Operation(summary = "Close the caller's analysis session")
    @ApiResponse(responseCode = "204", description = "The session is closed, or there was none")
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege, or is an open-access caller")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.session.close")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @DeleteMapping("/workbench/session")
    public ResponseEntity<Void> close(CallerContext caller) {
        try {
            workbench.close(caller.owner());
        } catch (RuntimeException e) {
            log.warn("Closing the caller's workbench session failed: {}", ErrorSummary.of(e));
        }
        papers.dropOwner(caller.owner()); // after the close, which ends a parse in progress
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
