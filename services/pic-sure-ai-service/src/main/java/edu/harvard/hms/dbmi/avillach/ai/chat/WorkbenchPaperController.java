package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.io.IOException;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperException;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperLimits;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/**
 * {@code POST /ai/workbench/paper}: reads a PDF in the caller's sandbox and keeps its text with the conversation, for the model to see from
 * the next message on, and the file too when the model may ask about pictures of its pages. The body is the file itself, so all of the 10
 * MB the gateway lets through is usable. The file's name is never sent here, and neither the file nor its text is logged. Exists only with
 * the workbench on, like the chat endpoint.
 */
@Tag(name = "AI workbench paper", description = "Attach a research paper to an analysis conversation")
@RestController
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class WorkbenchPaperController {

    private static final Logger log = LoggerFactory.getLogger(WorkbenchPaperController.class);
    private static final int BYTES_PER_MB = 1024 * 1024;

    private final WorkbenchTools workbench;
    private final ConversationStore conversations;
    private final PaperStore papers;
    private final PaperLimits limits;
    private final WorkbenchAudit audit;

    WorkbenchPaperController(
        WorkbenchTools workbench, ConversationStore conversations, PaperStore papers, PaperLimits limits, WorkbenchAudit audit
    ) {
        this.audit = audit;
        this.workbench = workbench;
        this.conversations = conversations;
        this.papers = papers;
        this.limits = limits;
    }

    @Operation(
        summary = "Attach a research paper to an analysis conversation",
        requestBody = @RequestBody(
            description = "The PDF file's bytes.", required = true,
            content = @Content(mediaType = MediaType.APPLICATION_PDF_VALUE, schema = @Schema(type = "string", format = "binary"))
        )
    )
    @ApiResponse(responseCode = "200", description = "The paper was read and is kept for as long as the conversation")
    @ApiResponse(responseCode = "400", description = "conversationId is missing or is not a plain id")
    @ApiResponse(responseCode = "401", description = "The Authorization header is missing or is not a bearer token")
    @ApiResponse(responseCode = "403", description = "The caller lacks the assisted-search privilege, or is an open-access caller")
    @ApiResponse(responseCode = "413", description = "The file is over the size limit")
    @ApiResponse(responseCode = "415", description = "The content type is not application/pdf")
    @ApiResponse(
        responseCode = "422",
        description = "The paper was refused, for the reason errorType names, or the conversation already has one. The message is for the "
            + "researcher."
    )
    @ApiResponse(responseCode = "503", description = "The analysis sandbox could not read the paper; the caller may try again")
    @AuditEvent(type = "SEARCH", action = "ai.workbench.paper")
    @PreAuthorize("hasAuthority('ASSISTED_SEARCH')")
    @PostMapping("/workbench/paper")
    public PaperUpload attach(@RequestParam(required = false) String conversationId, HttpServletRequest request, CallerContext caller)
        throws IOException {
        // Read before anything is refused: an answer sent while the gateway is still writing the file can reach it as a broken connection.
        byte[] pdf = request.getInputStream().readNBytes(limits.maxBytes() + 1);
        String outcome = "error";
        int pages = 0;
        try {
            PaperUpload attached = attach(conversationId, request.getContentType(), pdf, caller.owner());
            outcome = "attached";
            pages = attached.pages();
            return attached;
        } catch (PicsureException e) {
            outcome = e.getErrorType();
            throw e;
        } finally {
            log.info("Paper upload: {}, {} pages, {} bytes", outcome, pages, pdf.length);
            audit.paperUploaded(caller.owner(), pages, pdf.length, outcome);
        }
    }

    private PaperUpload attach(String conversationId, String contentType, byte[] pdf, String owner) {
        if (!isPdf(contentType)) {
            throw new PicsureException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "paper_not_pdf", message(PaperException.Reason.NOT_PDF));
        }
        if (conversationId == null || !ToolUseLoopService.WORKBENCH_CONVERSATION_ID.matcher(conversationId).matches()) {
            throw ToolUseLoopService.invalidConversationId();
        }
        ConversationStore.Key key = new ConversationStore.Key(owner, conversationId);
        conversations.turns(key); // drops the conversation, and its paper with it, if it has idled out
        if (papers.find(key).isPresent()) {
            throw alreadyAttached();
        }
        if (pdf.length > limits.maxBytes()) {
            throw new PicsureException(
                HttpStatus.PAYLOAD_TOO_LARGE, "paper_too_large", "This PDF is over the " + megabytes(limits.maxBytes()) + " MB limit."
            );
        }
        PaperText text = read(owner, pdf);
        // The file itself is kept only to draw its pages from.
        Paper paper = new Paper(UUID.randomUUID().toString(), text, workbench.imagesOn() ? pdf : null);
        // Opening it reports the drops it causes or finds before it returns, so none of them can take the paper added after it.
        conversations.open(key);
        if (!papers.putIfAbsent(key, paper)) {
            throw alreadyAttached();
        }
        conversations.open(key); // registers it again if it was dropped in between, or nothing would ever drop the paper
        return new PaperUpload(paper.id(), text.pages().size(), workbench.imagesOn());
    }

    private PaperText read(String owner, byte[] pdf) {
        try {
            return workbench.readPaper(owner, pdf, limits);
        } catch (PaperException e) {
            throw new PicsureException(
                HttpStatus.UNPROCESSABLE_ENTITY, "paper_" + e.reason().name().toLowerCase(Locale.ROOT), message(e.reason())
            );
        } catch (WorkbenchException e) {
            log.warn("Reading a paper failed: {}", ErrorSummary.of(e));
            throw new PicsureException(
                HttpStatus.SERVICE_UNAVAILABLE, "paper_unavailable", "The paper could not be read right now. Please try again."
            );
        }
    }

    private String message(PaperException.Reason reason) {
        return switch (reason) {
            case NOT_PDF -> "Only PDF files are accepted.";
            case DAMAGED -> "This PDF could not be read. It may be damaged.";
            case LOCKED -> "This PDF is password-protected or locked.";
            case NO_TEXT -> "This PDF has no readable text. It may be a scan.";
            case TOO_MANY_PAGES -> String.format(Locale.US, "This PDF is over the %,d page limit.", limits.maxPages());
            case TOO_MUCH_TEXT -> String.format(Locale.US, "This PDF has more text than the %,d character limit.", limits.maxTextChars());
            case TIMEOUT -> "This PDF took too long to read.";
        };
    }

    private static PicsureException alreadyAttached() {
        return new PicsureException(
            HttpStatus.UNPROCESSABLE_ENTITY, "paper_already_attached",
            "This conversation already has a paper. Start a new conversation to use a different one."
        );
    }

    private static boolean isPdf(String contentType) {
        try {
            return contentType != null && MediaType.APPLICATION_PDF.isCompatibleWith(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    /** Whole megabytes as a whole number, anything else with one decimal. */
    private static String megabytes(int bytes) {
        return bytes % BYTES_PER_MB == 0 ? Integer.toString(bytes / BYTES_PER_MB)
            : String.format(Locale.US, "%.1f", bytes / (double) BYTES_PER_MB);
    }
}
