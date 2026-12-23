package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * {@code GET /ai/workbench/download}: the code the model ran in the caller's own conversation, as {@code .ipynb} or {@code .py}. It is
 * built from the conversation's cell log and the loaded-file records, never from a cell's output, a view or anything in the sandbox, so
 * nothing computed leaves with it. The model may have saved a layout of its own ({@code save_notebook}); otherwise the file holds every
 * kept cell in run order. {@code X-Download-Reproduced} says whether a replay of exactly these cells matched; a file that did not is still
 * offered, labelled. Exists only with the workbench on, like the chat endpoint.
 */
@Tag(name = "AI workbench download", description = "The code of an analysis, without its outputs")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchDownloadController {

    static final String NO_KEPT_CELLS =
        "There is no code to download yet: no analysis cell in this conversation ran successfully and was kept.";

    private final CellLogStore logs;
    private final ConversationStore conversations;
    private final AnalysisWorkbench workbench;
    private final WorkbenchAudit audit;

    public WorkbenchDownloadController(
        CellLogStore logs, ConversationStore conversations, AnalysisWorkbench workbench, WorkbenchAudit audit
    ) {
        this.workbench = workbench;
        this.audit = audit;
        this.logs = logs;
        this.conversations = conversations;
    }

    @Operation(summary = "Download the code of an analysis conversation")
    @ApiResponse(responseCode = "200", description = "The file's bytes, as application/octet-stream")
    @ApiResponse(responseCode = "400", description = "conversationId is missing, or format is missing or not ipynb or py")
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege")
    @ApiResponse(responseCode = "404", description = "The service holds no such conversation for this caller")
    @ApiResponse(responseCode = "422", description = "The conversation has no kept cells; the body's message says so in plain words")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.download")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @GetMapping("/workbench/download")
    public ResponseEntity<byte[]> download(
        @RequestParam(required = false) String conversationId, @RequestParam(required = false) String format, CallerContext caller
    ) {
        if (!"ipynb".equals(format) && !"py".equals(format) || conversationId == null || conversationId.isEmpty()) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        ConversationStore.Key key = new ConversationStore.Key(caller.owner(), conversationId);
        Optional<CellLog> held =
            ToolUseLoopService.WORKBENCH_CONVERSATION_ID.matcher(conversationId).matches() && !conversations.turns(key).isEmpty()
                ? logs.existing(key)
                : Optional.empty();
        if (held.isEmpty()) {
            return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        }
        CellLog log = held.get();
        List<LoggedCell> kept = log.kept();
        if (kept.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(("{\"message\":\"" + NO_KEPT_CELLS + "\"}").getBytes(StandardCharsets.UTF_8));
        }
        Map<String, LoggedCell> keptById = new LinkedHashMap<>();
        kept.forEach(cell -> keptById.put(cell.cellId(), cell));
        List<NotebookItem> items = log.effectiveLayout();
        boolean reproduced = log.reproduced();
        byte[] file = "ipynb".equals(format) ? NotebookBuilder.build(items, keptById, log.files(), reproduced)
            : PyScriptBuilder.build(items, keptById, log.files(), reproduced);
        audit.downloaded(caller.owner(), workbench.sessionId(caller.owner()).orElse(null), format);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
            .header("X-Download-Reproduced", String.valueOf(reproduced)).contentType(MediaType.APPLICATION_OCTET_STREAM).body(file);
    }
}
