package edu.harvard.hms.dbmi.avillach.ai.chat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * {@code POST /ai/workbench/chat}: the chat of {@link ChatController} with the code-execution tools ({@link WorkbenchTools}) offered, and
 * the response carrying a reference to each view the turn produced. It exists only when both {@code picsure.ai.enabled} and
 * {@code picsure.ai.workbench.enabled} are on, so with either off it answers 404. The plain chat endpoint never offers the tools.
 *
 * <p>The caller needs {@code ASSISTED_SEARCH}, the same privilege as plain chat: the turn's dictionary and count lookups reach
 * {@code pic-sure-mcp} on it. That guard and the {@code picsure.ai.workbench.enabled} switch are the whole gate except one rule the loop
 * enforces: a request that asks for open access is refused with 403. There is deliberately no separate workbench privilege; see the
 * README's "Who can use it" for how to add one. Replies are stored in the same {@link TurnResultStore} as plain chat but kept apart per
 * endpoint, under the same once-per-{@code requestId} rules ({@link TurnGate}).
 */
@Tag(name = "AI workbench chat", description = "AI-assisted analysis on loaded data")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchChatController {

    private final WorkbenchOrchestrator orchestrator;
    private final TurnGate gate;

    public WorkbenchChatController(WorkbenchOrchestrator orchestrator, TurnResultStore results) {
        this.orchestrator = orchestrator;
        this.gate = new TurnGate(results, "/workbench/chat");
    }

    @Operation(summary = "Send a chat message to the analysis workbench")
    @ApiResponse(responseCode = "200", description = "The model's reply, any query state the turn changed, and the views its code produced")
    @ApiResponse(responseCode = "400", description = "A required field is missing or blank")
    @ApiResponse(responseCode = "401", description = "The Authorization header is missing or is not a bearer token")
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege, or is an open-access caller")
    @ApiResponse(responseCode = "409", description = "This message is still being answered, under this requestId or another")
    @ApiResponse(responseCode = "410", description = "The paper the message names is no longer held; attach it again")
    @ApiResponse(responseCode = "422", description = "This requestId was already used for a different message or state")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.chat")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @PostMapping("/workbench/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request, CallerContext caller) {
        return gate.runWithProgress(request, caller, orchestrator::handleWorkbench);
    }

    @Operation(summary = "Fetch the reply to a workbench message sent earlier")
    @ApiResponse(
        responseCode = "200", description = "The reply, as the original request would have returned it",
        content = @Content(schema = @Schema(implementation = ChatResponse.class))
    )
    @ApiResponse(
        responseCode = "202",
        description = "The message is still being answered; try again shortly. The body lists the cells started so far, each running or done, "
            + "and the assistant's updates. There is no body until there is one of either.",
        content = @Content(schema = @Schema(implementation = TurnProgress.View.class))
    )
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege")
    @ApiResponse(responseCode = "404", description = "No reply is stored: the message never arrived, failed, or its reply has expired")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.chat.result")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @GetMapping("/workbench/chat/{requestId}")
    public ResponseEntity<TurnAnswer> result(@PathVariable String requestId, CallerContext caller) {
        return gate.resultWithProgress(requestId, caller);
    }
}
