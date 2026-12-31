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
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * {@code GET /ai/workbench/download}: the code the model ran in the caller's own conversation, as {@code .ipynb} or {@code .py}, or the
 * draft report the model wrote about it. The code files are built from the conversation's cell log and the loaded-file records, never from
 * a cell's output, a view or anything in the sandbox, so nothing computed leaves with them. The report does carry results, those that
 * {@link edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs} lets through, and is offered only where reports are switched on. The
 * model may have saved a layout of its own ({@code save_notebook}); otherwise the file holds every kept cell in run order.
 * {@code X-Download-Reproduced} says whether a replay of exactly these cells matched; a file that did not is still offered, labelled.
 * Exists only with the workbench on, like the chat endpoint.
 */
@Tag(name = "AI workbench download", description = "The code of an analysis without its outputs, or a draft report with them")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchDownloadController {

    static final String NO_KEPT_CELLS =
        "There is no code to download yet: no analysis cell in this conversation ran successfully and was kept.";

    static final String NO_REPORT = "There is no draft report ready. Ask the assistant to write one.";
    static final String RESULTS_GONE = "The results for this report are no longer in memory. Ask the assistant to run the analysis again.";

    private final CellLogStore logs;
    private final ConversationStore conversations;
    private final AnalysisWorkbench workbench;
    private final WorkbenchAudit audit;
    private final ReportTools reports;

    WorkbenchDownloadController(
        CellLogStore logs, ConversationStore conversations, AnalysisWorkbench workbench, WorkbenchAudit audit, ReportTools reports
    ) {
        this.workbench = workbench;
        this.audit = audit;
        this.reports = reports;
        this.logs = logs;
        this.conversations = conversations;
    }

    @Operation(summary = "Download the code of an analysis conversation, or its draft report")
    @ApiResponse(responseCode = "200", description = "The file's bytes, as application/octet-stream")
    @ApiResponse(
        responseCode = "400",
        description = "conversationId is missing, or format is missing or not ipynb, py or, where reports are on, report"
    )
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege")
    @ApiResponse(responseCode = "404", description = "The service holds no such conversation for this caller")
    @ApiResponse(responseCode = "422", description = "There is nothing to download yet; the body's message says why in plain words")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.download")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @GetMapping("/workbench/download")
    public ResponseEntity<byte[]> download(
        @RequestParam(required = false) String conversationId, @RequestParam(required = false) String format, CallerContext caller
    ) {
        boolean report = "report".equals(format) && reports.enabled();
        if (!report && !"ipynb".equals(format) && !"py".equals(format) || conversationId == null || conversationId.isEmpty()) {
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
            return refused(report ? NO_REPORT : NO_KEPT_CELLS);
        }
        Map<String, LoggedCell> keptById = new LinkedHashMap<>();
        kept.forEach(cell -> keptById.put(cell.cellId(), cell));
        if (report) {
            return report(log, keptById, caller);
        }
        List<NotebookItem> items = log.effectiveLayout();
        boolean reproduced = log.reproduced();
        byte[] file = "ipynb".equals(format) ? NotebookBuilder.build(items, keptById, log.files(), reproduced)
            : PyScriptBuilder.build(items, keptById, log.files(), reproduced);
        return file(file, reproduced, format, caller);
    }

    private ResponseEntity<byte[]> report(CellLog log, Map<String, LoggedCell> keptById, CallerContext caller) {
        ReportDraft draft = log.readyReport().orElse(null);
        if (draft == null) {
            return refused(NO_REPORT);
        }
        List<LoggedCell> cells = draft.cellIds().stream().map(keptById::get).toList();
        Map<String, List<CellOutput.Item>> outputs = reports.outputsOf(caller.owner(), cells);
        if (cells.stream().noneMatch(cell -> cell.viewRef() != null && outputs.containsKey(cell.cellId()))) {
            return refused(RESULTS_GONE);
        }
        return file(ReportNotebookBuilder.build(draft, keptById, outputs, log.loads()), draft.reproduced(), "report", caller);
    }

    private static ResponseEntity<byte[]> refused(String message) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON).body(("{\"message\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    private ResponseEntity<byte[]> file(byte[] file, boolean reproduced, String format, CallerContext caller) {
        audit.downloaded(caller.owner(), workbench.sessionId(caller.owner()).orElse(null), format);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
            .header("X-Download-Reproduced", String.valueOf(reproduced)).contentType(MediaType.APPLICATION_OCTET_STREAM).body(file);
    }
}
