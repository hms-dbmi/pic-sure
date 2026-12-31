package edu.harvard.hms.dbmi.avillach.ai.chat;

import edu.harvard.hms.dbmi.avillach.commons.request.LogSanitizer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.github.benmanes.caffeine.cache.Ticker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import edu.harvard.hms.dbmi.avillach.ai.error.ErrorSummary;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.AssistantToolCallEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.UserEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelUnavailableException;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;

/**
 * Runs one chat turn's tool-use loop. The dictionary/count lookups are dispatched to {@link McpToolGateway}; the query/facets/search
 * proposal tool ({@link ProposeQueryTool}) is the one exception, handled entirely locally -- it is not a data-access call, so it never
 * reaches the gateway (see {@link ProposeQueryTool}'s class Javadoc for why).
 *
 * <p>The request's own {@code query}/{@code facets}/{@code search} are validated before anything else ({@link ChatStateValidator}). A
 * proposal that passes every check -- shape, concept paths and facets all seen in a tool result this turn -- is held, and the final
 * {@link ChatResponse} carries each of {@code query}/{@code facets}/{@code search} only if a held proposal differs from what the request
 * arrived with. Each part returned replaces that part of the researcher's state whole.
 *
 * <p>A returned {@code query} carries only the model-settable fields ({@code select}, {@code phenotypicClause}, {@code genomicFilters}):
 * the UI puts those three onto its own query, keeping the fields the model never sets ({@code expectedResultType},
 * {@code authorizationFilters}, ...), and runs the result. So nothing that failed a check is ever held: a rejected proposal exists only as
 * a tool error the model can repair, and what the model wrote is never echoed -- the response is rebuilt from the validated fields. If the
 * iteration cap is hit, whatever was already accepted still counts; a proposal still being repaired simply never was.
 *
 * <p>A turn starts from its conversation's earlier turns ({@link EarlierTurns}) and, once it has a response, is added to them. A turn that
 * fails, or ends in the fallback reply, is not added, so its retry starts from the same place. One cut off after it found something is
 * added, and the next turn is shown what it found, so "continue" does not start over.
 */
@Service
class ToolUseLoopService implements ChatOrchestrator, WorkbenchOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ToolUseLoopService.class);

    private static final String PROMPT_TEMPLATE = loadPrompt("/prompts/system-prompt.txt");

    /** Open-access callers get obfuscated counts: the only counts the MCP gateway can run. */
    static final String OPEN_PROMPT = PROMPT_TEMPLATE.replace(
        "{{capabilities}}", "You can search the data dictionary, list facets, and run obfuscated open-access counts,"
    ).replace(
        "{{counts}}",
        "Counts are obfuscated open-access counts that ignore the researcher's consents: say so, and never present one as an exact or authorized number."
    );

    /**
     * A logged-in researcher on an authorized page gets exact counts only, so an obfuscated number is never taken for theirs. Open-access
     * pages and open callers get the open counts instead; the two are never offered together.
     */
    static final String AUTHORIZED_PROMPT = PROMPT_TEMPLATE.replace(
        "{{capabilities}}",
        "You can search the data dictionary and list facets, both limited to the studies the researcher can access, and run exact counts filtered by the researcher's own consents,"
    ).replace(
        "{{counts}}",
        "The authorized count tools give exact counts, limited to the studies and consents the researcher can access. A count of zero is a real result: report it as zero and do not guess why. If a count is refused for lack of access, say so and that they may need to request access to that data. You have no open-access counts here; if they ask for an open-access number or a feasibility check beyond their access, say the Discover page gives those."
    );

    /** The updates to the researcher that each give the turn a fresh {@link #maxIterations}, so telling them something costs no work. */
    private static final int UPDATES_WITH_FRESH_ROUNDS = 2;

    static final Pattern WORKBENCH_CONVERSATION_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    static PicsureException invalidConversationId() {
        return new PicsureException(
            HttpStatus.BAD_REQUEST, "invalid_conversation_id",
            "conversationId must be 1 to 128 letters, digits, dots, colons, underscores or hyphens."
        );
    }

    private static final String WORKBENCH_PROMPT = loadPrompt("/prompts/workbench-prompt.txt");
    /** Added to the workbench prompt when the model may ask about pictures. */
    private static final String REPORT_PROMPT = loadPrompt("/prompts/report-prompt.txt");
    private static final String CHART_IMAGES_PROMPT = loadPrompt("/prompts/chart-images-prompt.txt");
    private static final String CHART_TEXT_ONLY_PROMPT = loadPrompt("/prompts/chart-text-only-prompt.txt");

    private static final String AUTHORIZED_COUNT_PARTICIPANTS = "authorized_count_participants";

    /** Tools that run on the authorized channel with the caller's token, which an open caller's token cannot use. */
    static final Set<String> AUTHORIZED_ONLY_TOOLS =
        Set.of(AUTHORIZED_COUNT_PARTICIPANTS, "authorized_cross_count", "authorized_study_counts", "search_genes");

    /** The obfuscated count tools, withheld from an authorized turn. */
    static final Set<String> OPEN_ONLY_TOOLS = Set.of("count_participants", "cross_count");

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String LIST_FACETS = "list_facets";
    /** The single-count tools; a successful call's query is kept for {@link #proposeCountedQuery}. */
    private static final Set<String> COUNTED_QUERY_TOOLS = Set.of("count_participants", AUTHORIZED_COUNT_PARTICIPANTS);

    /**
     * The cross-count tools, and the per-study count tool, whose studies are consent paths or dataset names. Their cells echo the paths the
     * query named, or, for an open CROSS_COUNT, internal consent paths the open channel put in, so their results never teach the path guard
     * a path.
     */
    private static final Set<String> CROSS_COUNT_TOOLS = Set.of("cross_count", "authorized_cross_count", "authorized_study_counts");
    static final String SEARCH_CONCEPTS = "search_concepts";
    static final String SEARCH_GENES = "search_genes";

    private static final int MAX_EMPTY_RETRIES = 2;

    /** Sent as a tool result, not a user message: Converse needs alternating turns and every tool call answered. */
    static final String CAP_REACHED_RESULT =
        "Not run: the limit on tool calls for this message is reached. Do not call any more tools. Answer the researcher now in words, "
            + "using only the tool results you already have; if nothing matched, say so and suggest what they could search for instead.";

    /** For a step the model sent together with one that failed: run anyway, it would report the earlier data as the new. */
    static final String EARLIER_STEP_FAILED_RESULT =
        "Not run: a step before this one in the same reply failed, so this one could have used the wrong data. Read that step's result, "
            + "put it right, then send this one again.";

    /** gpt-oss retries a failing call with small argument changes that can't fix a server-side error, burning the iteration cap. */
    static final int MAX_REPEATED_FAILURES = 3;

    static final String REPEATED_FAILURE_NOTE =
        " (This tool already failed with this same error in this message, so retrying it, even with different arguments, will not help. "
            + "Use a different tool if one can answer, or answer the researcher now in words from the results you have and say what "
            + "could not be looked up.)";

    static final String REPEATED_FAILURE_STOP_RESULT =
        "This tool has failed the same way " + MAX_REPEATED_FAILURES + " times in this message, so no more tools will run. Do not call "
            + "any more tools. Answer the researcher now in words, using only the tool results you already have, and say what could not "
            + "be looked up.";

    static final String FALLBACK_TEXT =
        "I wasn't able to finish gathering the information for this request. Please try rephrasing, or ask again.";

    /** Sent in place of the fallback when the turn found something: it is kept, with its lookups, so "continue" picks up from there. */
    static final String CONTINUE_TEXT =
        "I haven't finished this yet, but I've kept what I found so far. Say \"continue\" and I'll carry on from here.";

    /** Sent in place of a model reply: asked to wrap up with no results, gpt-oss wrote a results table that no code had computed. */
    static final String UNFINISHED_ANALYSIS_TEXT =
        "I reached the step limit for this message before the analysis was finished, so I'm not giving a summary. Only output shown "
            + "in a code cell was computed. Say \"continue\" to carry on.";

    /**
     * What the researcher is told when the conversation they continued was dropped to make room; see {@link ConversationStore#evictionOf}.
     */
    static final String LIMIT_NOTICE = "Only a few conversations are kept at a time, so this one was closed to make room for newer ones. "
        + "Your earlier messages here are no longer available, so this message starts a new conversation.";
    static final String CLEANUP_NOTICE = "This conversation was cleared during routine system cleanup. "
        + "Your earlier messages here are no longer available, so this message starts a new conversation.";

    private final ConverseModelClient modelClient;
    private final McpToolGateway toolGateway;
    private final ProposeQueryTool proposeQueryTool;
    private final int maxIterations;
    /** {@link #maxIterations} for a message sent with a paper: finding its variables takes many searches before any data is loaded. */
    private final int paperMaxIterations;
    private final Set<String> excludedTools;
    private final ConversationStore conversations;
    /** Null when the workbench is switched off, so no turn can offer or run its tools. */
    private final WorkbenchTools workbenchTools;
    /** Null when the workbench is switched off, like {@link #workbenchTools}. */
    private final PaperStore papers;

    ToolUseLoopService(ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations) {
        this(modelClient, toolGateway, proposeQueryTool, maxIterations, newConversationStore());
    }

    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations,
        ConversationStore conversations
    ) {
        this(modelClient, toolGateway, proposeQueryTool, maxIterations, Set.of(), conversations);
    }

    /**
     * A store for tests and the convenience constructors above. Its limits are fixed here and do not follow {@code application.yml}: the
     * running service gets its store from Spring, bound to {@code picsure.ai.conversation.*}.
     */
    static ConversationStore newConversationStore() {
        return new InMemoryConversationStore(Duration.ofHours(1), 50, 50_000_000L, 2, 10_000, Ticker.systemTicker());
    }

    /**
     * @param excludedTools gateway tool names withheld from the model and refused if it requests them anyway -- tools the connected UI has
     *        no use for. Costs input tokens on every model call otherwise, since the definitions are resent each time.
     */
    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations,
        Set<String> excludedTools, ConversationStore conversations
    ) {
        this(modelClient, toolGateway, proposeQueryTool, maxIterations, excludedTools, conversations, (WorkbenchTools) null);
    }

    @Autowired
    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool,
        @Value("${picsure.ai.max-tool-iterations:8}") int maxIterations,
        @Value("${picsure.ai.mcp.excluded-tools:get_adapter_code}") Set<String> excludedTools, ConversationStore conversations,
        ObjectProvider<WorkbenchTools> workbenchTools, ObjectProvider<PaperStore> papers,
        @Value("${picsure.ai.workbench.paper.max-tool-iterations:20}") int paperMaxIterations
    ) {
        this(
            modelClient, toolGateway, proposeQueryTool, maxIterations, excludedTools, conversations, workbenchTools.getIfAvailable(),
            papers.getIfAvailable(), paperMaxIterations
        );
    }

    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations,
        Set<String> excludedTools, ConversationStore conversations, WorkbenchTools workbenchTools
    ) {
        this(modelClient, toolGateway, proposeQueryTool, maxIterations, excludedTools, conversations, workbenchTools, null);
    }

    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations,
        Set<String> excludedTools, ConversationStore conversations, WorkbenchTools workbenchTools, PaperStore papers
    ) {
        this(
            modelClient, toolGateway, proposeQueryTool, maxIterations, excludedTools, conversations, workbenchTools, papers, maxIterations
        );
    }

    ToolUseLoopService(
        ConverseModelClient modelClient, McpToolGateway toolGateway, ProposeQueryTool proposeQueryTool, int maxIterations,
        Set<String> excludedTools, ConversationStore conversations, WorkbenchTools workbenchTools, PaperStore papers, int paperMaxIterations
    ) {
        this.papers = papers;
        this.workbenchTools = workbenchTools;
        this.modelClient = modelClient;
        this.toolGateway = toolGateway;
        this.proposeQueryTool = proposeQueryTool;
        this.maxIterations = maxIterations;
        this.paperMaxIterations = Math.max(maxIterations, paperMaxIterations);
        this.excludedTools = Set.copyOf(excludedTools);
        this.conversations = conversations;
    }

    @Override
    public ChatResponse handle(ChatRequest request, CallerContext caller) {
        return handle(request, caller, false, new TurnProgress());
    }

    @Override
    public ChatResponse handleWorkbench(ChatRequest request, CallerContext caller, TurnProgress progress) {
        if (workbenchTools == null) {
            throw new IllegalStateException("The workbench is switched off");
        }
        return handle(request, caller, true, progress);
    }

    private ChatResponse handle(ChatRequest request, CallerContext caller, boolean workbench, TurnProgress progress) {
        MDC.put("conversationId", request.conversationId());
        MDC.put("chatRequestId", request.requestId());
        TurnStats stats = new TurnStats();
        try {
            // Inside the try so a rejected request still gets its one turn line (a WARN naming the invalid field).
            ProposeQueryInput currentQuery = ChatStateValidator.requireValid(request);
            if (workbench && !WORKBENCH_CONVERSATION_ID.matcher(request.conversationId()).matches()) {
                // The id names a kernel in the sandbox, so it is held to a plain shape before it gets there.
                throw invalidConversationId();
            }
            if (workbench && request.openAccessRequested()) {
                throw new PicsureException(
                    HttpStatus.FORBIDDEN, "workbench_not_open_access", "The analysis workbench is not available to open-access callers."
                );
            }
            // An open-access page narrows the tools and prompt only; the conversation stays keyed by who the caller really is.
            CallerContext effective = request.openAccessRequested() ? caller.asOpenAccess() : caller;
            return handleTurn(request, caller.owner(), effective, stats, currentQuery, workbench, progress);
        } catch (PicsureException e) {
            resetKernelAfterFailedTurn(caller.owner(), request.conversationId(), stats);
            logFailedTurn(caller, stats, e.getStatus(), e.getErrorType(), e.getCause() == null ? e : e.getCause());
            throw e;
        } catch (RuntimeException e) {
            resetKernelAfterFailedTurn(caller.owner(), request.conversationId(), stats);
            logFailedTurn(caller, stats, HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", e);
            // Already logged in one line; escaping as-is, the servlet container would log it again with its full stack trace.
            throw new PicsureException(
                HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Something went wrong answering this message. Please try again."
            );
        } finally {
            MDC.remove("conversationId");
            MDC.remove("chatRequestId");
        }
    }

    /**
     * A turn that fails or ends in the fallback text is retried from scratch, and the model may write the same cells again. Restarting the
     * kernel means a retry never builds on what the failed turn's cells changed. The session and its loaded data are kept: setting them up
     * again is the expensive part.
     */
    private void resetKernelAfterFailedTurn(String owner, String conversationId, TurnStats stats) {
        if (stats.cellLogCheckpoint != null && workbenchTools != null) {
            // The retry runs the same cells again, so what the failed turn logged (cells, drops, files) must not stay.
            workbenchTools.rollBack(owner, conversationId, stats.cellLogCheckpoint);
        }
        if (stats.codeRan && workbenchTools != null) {
            workbenchTools.resetKernel(owner, conversationId);
        }
    }

    /** One sentence per line in the file, so prompt edits diff cleanly; joined back into one paragraph. */
    static String loadPrompt(String resource) {
        try (InputStream in = ToolUseLoopService.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).filter(line -> !line.isEmpty())
                .collect(Collectors.joining(" "));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private enum Stop {
        NONE, ITERATION_CAP, REPEATED_FAILURE
    }

    /**
     * @param tool a tool name
     * @return whether the concept paths in that tool's results may be used in a tool call or a proposal, which is false for the cross-count
     *         tools; a reply may still name them (see {@link TurnState#quotablePaths})
     */
    static boolean teachesPaths(String tool) {
        return !CROSS_COUNT_TOOLS.contains(tool);
    }

    private static boolean isAuthorized(CallerContext caller) {
        return GatewayUserResolver.ACCESS_TYPE_AUTHORIZED.equals(caller.accessType());
    }

    private boolean isExcluded(String tool, CallerContext caller) {
        return excludedTools.contains(tool) || (isAuthorized(caller) ? OPEN_ONLY_TOOLS : AUTHORIZED_ONLY_TOOLS).contains(tool);
    }

    private ChatResponse handleTurn(
        ChatRequest request, String owner, CallerContext caller, TurnStats stats, ProposeQueryInput currentQuery, boolean workbench,
        TurnProgress progress
    ) {
        ConversationStore.Key conversation = new ConversationStore.Key(owner, request.conversationId());
        List<ConversationTurn> earlier = conversations.turns(conversation);
        // After the turns are read, which drops a conversation that has idled out, and its paper with it.
        Paper paper = workbench ? requirePaper(request.paperId(), conversation) : null;
        List<ToolDefinition> tools = new ArrayList<>(listTools(caller).stream().filter(tool -> !isExcluded(tool.name(), caller)).toList());
        String systemPrompt = isAuthorized(caller) ? AUTHORIZED_PROMPT : OPEN_PROMPT;
        tools.add(proposeQueryTool.definition());
        if (workbench) {
            stats.cellLogCheckpoint = workbenchTools.checkpoint(owner, request.conversationId());
            tools.addAll(workbenchTools.definitions(paper != null));
            systemPrompt =
                systemPrompt + " " + WORKBENCH_PROMPT + " " + (workbenchTools.imagesOn() ? CHART_IMAGES_PROMPT : CHART_TEXT_ONLY_PROMPT);
            if (workbenchTools.reportsOn()) {
                systemPrompt = systemPrompt + " " + REPORT_PROMPT;
                if (workbenchTools.isReportOutOfDate(owner, request.conversationId())) {
                    systemPrompt = systemPrompt + " " + WorkbenchTools.REPORT_OUT_OF_DATE;
                }
            }
        }
        if (paper != null) {
            systemPrompt = systemPrompt + " " + PaperPrompt.rules(workbenchTools.imagesOn());
        }
        Optional<ConversationStore.Eviction> evicted = earlier.isEmpty() ? conversations.evictionOf(conversation) : Optional.empty();
        List<ConversationEntry> history = new ArrayList<>(EarlierTurns.entries(earlier, paper));
        int maxFilters = proposeQueryTool.maxFilters();
        String message =
            CurrentState.appendedTo(request, currentQuery, EarlierTurns.removedByHand(earlier, currentQuery, maxFilters), maxFilters);
        log.debug("Message as the model sees it (earlierTurns={}): {}", earlier.size(), LogSanitizer.clean(message));
        // After the log line, so the paper's text is in none.
        history
            .add(new UserEntry(paper == null || EarlierTurns.anySentWith(earlier, paper) ? message : PaperPrompt.before(paper, message)));
        TurnState state = new TurnState(currentQuery);
        state.paper = paper;
        state.workbenchOffered = workbench;
        state.progress = progress;
        state.owner = owner;
        state.conversationId = request.conversationId();
        state.removedByHand = EarlierTurns.removedPathsByHand(earlier, currentQuery, maxFilters);
        state.maxFilters = maxFilters;
        state.currentSearch = ChatStateValidator.searchText(request.search());
        state.asksAboutEarlierCode = ReplyText.asksAboutEarlierCode(request.message());
        // Before the request's own state, as the provenance.
        EarlierTurns.learnInto(state, earlier);
        // Only the modeled fields, the ones CurrentState shows the model: a path in authorizationFilters was never shown to it.
        state.queryLocked = currentQuery != null && currentQuery.exceedsSizeLimit(maxFilters);
        if (currentQuery != null && !state.queryLocked) {
            JsonNode shown = ChatStateValidator.toJson(currentQuery);
            state.conceptPaths.learnFrom(shown);
            state.quotablePaths.learnFrom(shown);
        }
        state.knownFacets.learnFrom(request.facets());

        int callBudget = paper == null ? maxIterations : paperMaxIterations;
        log.debug("Chat turn start: tools={} maxIterations={}", tools.stream().map(ToolDefinition::name).toList(), callBudget);

        ModelTurnResult turn = callModel(systemPrompt, history, tools, stats);
        int emptyRetries = 0;
        while (stats.modelCalls < callBudget && !state.toolsStopped) {
            List<String> unknownPaths = turn.hasToolCalls() || state.pathRepairAsked ? List.of() : unknownPathsIn(turn.text(), state);
            if (turn.hasToolCalls()) {
                history.add(new AssistantToolCallEntry(turn.text(), turn.toolCalls()));
                int updatesBefore = state.updates.size();
                dispatchToolCalls(turn.toolCalls(), history, caller, state, stats);
                if (state.updates.size() > updatesBefore && updatesBefore < UPDATES_WITH_FRESH_ROUNDS) {
                    // Never fewer than the turn already had: a paper's own limit can be further off than this.
                    callBudget = Math.max(callBudget, stats.modelCalls + maxIterations);
                }
            } else if (isEmptyReply(turn) && !state.hasProposal() && emptyRetries < MAX_EMPTY_RETRIES) {
                // gpt-oss sometimes ends with no content right after tool results; asking again samples a fresh reply.
                emptyRetries++;
                stats.corrections.add("emptyReplyRetry");
                log.debug("Model call #{} returned no content; retrying ({}/{})", stats.modelCalls, emptyRetries, MAX_EMPTY_RETRIES);
            } else if (!unknownPaths.isEmpty()) {
                // Asked once; a reply that is still wrong goes out as written rather than hiding what the model invented.
                state.pathRepairAsked = true;
                stats.corrections.add("pathRepair");
                log.debug(
                    "Reply names {} path(s) no tool returned; asking the model to correct them: {}", unknownPaths.size(),
                    LogSanitizer.clean(unknownPaths)
                );
                history.add(new AssistantToolCallEntry(turn.text(), List.of()));
                history.add(new UserEntry(pathRepairMessage(unknownPaths, state.quotablePaths)));
            } else if (claimsUnmadeSelectionChange(turn, state)) {
                // Told plainly that nothing was added, gpt-oss still wrote that it was, because that is what the researcher asked for.
                state.selectionRepairAsked = true;
                stats.corrections.add("selectionRepair");
                log.debug("Reply says the selected variables changed but no query was accepted; asking the model to correct it");
                history.add(new AssistantToolCallEntry(turn.text(), List.of()));
                history.add(new UserEntry(SELECTION_REPAIR_MESSAGE));
            } else if (claimsUnrunCode(turn, state)) {
                // The model answers "Run: x = 1" with "I ran it" and no tool call, imitating its own earlier replies. One chance to run it.
                state.codeClaimRepairAsked = true;
                stats.corrections.add("codeClaimRepair");
                log.debug("Reply says code ran or data loaded but no tool did this message; asking the model to run it or say so");
                history.add(new AssistantToolCallEntry(turn.text(), List.of()));
                history.add(new UserEntry(CODE_CLAIM_REPAIR_MESSAGE));
            } else {
                break;
            }
            turn = callModel(systemPrompt, history, tools, stats);
        }
        // toolsStopped usually ends the loop on a reply in words, so it is checked first: the model answered after tool use was cut short.
        Stop stop = state.toolsStopped ? Stop.REPEATED_FAILURE : turn.hasToolCalls() ? Stop.ITERATION_CAP : Stop.NONE;
        boolean unfinishedAnalysis = stop == Stop.ITERATION_CAP && state.workbenchOffered && isAnalysisUnfinished(turn.toolCalls(), state);
        if (turn.hasToolCalls() && !unfinishedAnalysis) {
            // One last call so the model can answer from the results it has; the total stays bounded at callBudget + 1.
            history.add(new AssistantToolCallEntry(turn.text(), turn.toolCalls()));
            turn.toolCalls().forEach(call -> history.add(new ToolResultEntry(call.id(), call.name(), CAP_REACHED_RESULT)));
            turn = callModel(systemPrompt, history, tools, stats);
        }
        if (!turn.hasToolCalls() && !state.hasProposal()) {
            proposeFromReply(turn.text(), history, caller, state, stats);
        }
        if (!turn.hasToolCalls() && !state.hasProposal()) {
            proposeCountedQuery(turn.text(), history, caller, state, stats);
        }

        // Still claiming after the correction: no result is better than an invented one, and the claim is not kept for the model to copy.
        boolean unrunClaim = !turn.hasToolCalls() && state.workbenchOffered && !state.analysisStepCalled && !state.asksAboutEarlierCode
            && ReplyText.claimsCodeRan(turn.text());
        String replyText =
            unfinishedAnalysis ? UNFINISHED_ANALYSIS_TEXT : turn.hasToolCalls() ? null : unrunClaim ? NO_CODE_RAN_TEXT : turn.text();
        ChatResponse response = respond(replyText, state, request).withViews(state.viewRefs).withCohortLoads(state.cohortLoads)
            .withCells(workbench ? workbenchTools.withChanges(owner, request.conversationId(), state.cells) : state.cells)
            .withUpdates(state.updates).withReport(workbench ? workbenchTools.reportState(owner, request.conversationId()) : null);
        List<String> proposed = new ArrayList<>();
        if (response.query() != null) {
            proposed.add("query");
        }
        if (response.facets() != null) {
            proposed.add("facets");
        }
        if (response.search() != null) {
            proposed.add("search");
        }
        boolean fallback = FALLBACK_TEXT.equals(response.response());
        boolean unfinished = !fallback && (unfinishedAnalysis || state.runRefusedAtLimit || CONTINUE_TEXT.equals(response.response()));
        ChatResponse answer = response.withUnfinished(unfinished);
        // A fallback is no answer to replay: the model would read it as its own earlier reply.
        if (fallback) {
            resetKernelAfterFailedTurn(owner, request.conversationId(), stats);
        } else {
            conversations.append(
                conversation,
                new ConversationTurn(
                    request.message(), response.response(), state.toolOutputs, response.query(), paper == null ? null : paper.id(),
                    unfinished
                )
            );
        }
        log.info(
            "Chat turn: outcome={} stop={} proposed=[{}] earlierTurns={} userId={} {}",
            fallback ? "fallback" : unfinished ? "unfinished" : "answered", stop.name().toLowerCase(Locale.ROOT),
            LogSanitizer.clean(String.join(", ", proposed)), earlier.size(), LogSanitizer.clean(caller.userId()),
            LogSanitizer.clean(stats.summary())
        );
        return evicted.map(why -> answer.withNotice(noticeFor(why))).orElse(answer);
    }

    /**
     * @return the conversation's paper, or null when the message was sent without one
     * @throws PicsureException a 410 when the service no longer holds the paper the message names, such as after a restart
     */
    private Paper requirePaper(String paperId, ConversationStore.Key conversation) {
        if (paperId == null) {
            return null;
        }
        return Optional.ofNullable(papers).flatMap(store -> store.find(conversation)).filter(held -> held.id().equals(paperId)).orElseThrow(
            () -> new PicsureException(HttpStatus.GONE, "paper_gone", "The paper is no longer available. Please attach it again.")
        );
    }

    /**
     * Whether the step limit cut an analysis short: code or a data load was still waiting to run, or the turn loaded data or ran code and
     * no cell ran to the end. A cell that did run may only have been the model looking around, so waiting code counts on its own.
     */
    private static boolean isAnalysisUnfinished(List<RequestedToolCall> notRun, TurnState state) {
        if (notRun.stream().anyMatch(call -> WorkbenchTools.ANALYSIS_STEPS.contains(call.name()))) {
            return true;
        }
        boolean analysed = !state.cells.isEmpty() || !state.cohortLoads.isEmpty();
        return analysed && state.cells.stream().noneMatch(cell -> cell.outcome() == CellOutcome.SUCCEEDED);
    }

    private static String noticeFor(ConversationStore.Eviction why) {
        return why == ConversationStore.Eviction.LIMIT ? LIMIT_NOTICE : CLEANUP_NOTICE;
    }

    /** 5xx is this service or a dependency failing; anything else is a request this turn could not serve. */
    private static void logFailedTurn(CallerContext caller, TurnStats stats, HttpStatus status, String errorType, Throwable error) {
        log.atLevel(status.is5xxServerError() ? Level.ERROR : Level.WARN).log(
            "Chat turn: outcome=error status={} errorType={} userId={} {} error={}", status.value(), errorType,
            LogSanitizer.clean(caller.userId()), LogSanitizer.clean(stats.summary()), LogSanitizer.clean(ErrorSummary.of(error))
        );
        log.debug("Failed turn, full error", error);
    }

    private List<ToolDefinition> listTools(CallerContext caller) {
        try {
            return toolGateway.listTools(caller);
        } catch (RuntimeException e) {
            PicsureException unavailable = new PicsureException(
                HttpStatus.SERVICE_UNAVAILABLE, "tools_unavailable", "The data dictionary is currently unavailable. Please try again."
            );
            unavailable.initCause(e);
            throw unavailable;
        }
    }

    /** gpt-oss sometimes writes its proposal as the reply instead of calling propose_query. */
    private void proposeFromReply(String text, List<ConversationEntry> history, CallerContext caller, TurnState state, TurnStats stats) {
        String arguments = ReplyText.proposalArguments(text);
        if (arguments != null) {
            stats.corrections.add("proposalFromReplyText");
            // The loop is over, so the model could not answer the question.
            state.selectionConfirmAsked = true;
            log.debug("Reply is a proposal written as text; checking it as a propose_query call");
            dispatchToolCalls(
                List.of(new RequestedToolCall("reply-text", ProposeQueryTool.NAME, arguments)), history, caller, state, stats
            );
        }
    }

    /** gpt-oss sometimes counts a cohort and says the query changed without ever calling propose_query. */
    private void proposeCountedQuery(String text, List<ConversationEntry> history, CallerContext caller, TurnState state, TurnStats stats) {
        if (state.lastCountedQuery != null && ReplyText.claimsQueryChanged(text)) {
            stats.corrections.add("countedQueryProposal");
            state.selectionConfirmAsked = true;
            log.debug("Reply says the query changed but nothing was proposed; checking the counted query as a propose_query call");
            String arguments = JSON.createObjectNode().set("query", state.lastCountedQuery).toString();
            dispatchToolCalls(
                List.of(new RequestedToolCall("counted-query", ProposeQueryTool.NAME, arguments)), history, caller, state, stats
            );
        }
    }

    private static boolean isEmptyReply(ModelTurnResult turn) {
        return turn.text() == null || turn.text().isBlank();
    }

    private static List<String> unknownPathsIn(String text, TurnState state) {
        return ReplyText.unknownPaths(ReplyText.cleaned(text, state.quotablePaths), state.quotablePaths);
    }

    static final String SELECTION_REPAIR_MESSAGE =
        "Your reply says the researcher's selected variables changed, but no proposal this message changed them: the propose_query "
            + "results say what their query, facets, and search are now. Write your whole reply to the researcher again, saying only what actually changed. "
            + "If you could not do what they asked, say so and what they can do instead. Do not mention this correction.";

    static final String CODE_CLAIM_REPAIR_MESSAGE =
        "Your reply says code ran or data was loaded, but you called no run_code or load_cohort tool for this message, so nothing ran. "
            + "If the researcher asked for it, call the tool now. Otherwise write your whole reply again saying only what you actually did, "
            + "and state no result you did not get from a tool. Do not mention this correction.";

    static final String NO_CODE_RAN_TEXT =
        "I didn't run any code or load any data for this message, so there are no results to report. Tell me what you'd like me to run, "
            + "or say \"run it\" and I will.";

    /** Whether the reply says code ran or data loaded when this message called nothing that could. */
    private static boolean claimsUnrunCode(ModelTurnResult turn, TurnState state) {
        return state.workbenchOffered && !turn.hasToolCalls() && !state.analysisStepCalled && !state.codeClaimRepairAsked
            && !state.asksAboutEarlierCode && ReplyText.claimsCodeRan(turn.text());
    }

    /** A counted query the reply says it applied is proposed after the loop instead, so that claim is left to it. */
    private static boolean claimsUnmadeSelectionChange(ModelTurnResult turn, TurnState state) {
        return !turn.hasToolCalls() && !state.selectionRepairAsked && state.query == null && ReplyText.claimsSelectionChanged(turn.text())
            && !(state.lastCountedQuery != null && ReplyText.claimsQueryChanged(turn.text()));
    }

    static String pathRepairMessage(List<String> unknownPaths, ConceptPaths paths) {
        StringBuilder message =
            new StringBuilder("Your reply names concept paths that no tool result returned, so the researcher cannot find them:\n");
        for (String path : unknownPaths) {
            String owner = paths.ownerOfValueIn(path);
            message.append("- `").append(path).append("`: ");
            if (owner != null) {
                message.append("\"").append(ConceptPaths.segments(path).getLast())
                    .append("\" is not a variable. It is one of the values of `").append(owner)
                    .append("`. Name that path and mention the value.\n");
            } else if (paths.isAncestorOfSeen(path)) {
                message.append(
                    "this is a parent of paths the results returned, but no tool returned it. Name the returned paths under it "
                        + "instead, each in full.\n"
                );
            } else {
                message.append("no tool returned this path. Use a path exactly as a tool returned it, or leave it out.\n");
            }
        }
        message.append("Write your whole reply to the researcher again with these paths fixed. Do not mention this correction.");
        return message.toString();
    }

    /** Attaches each accepted proposal part that actually differs from the state the request arrived with. */
    private ChatResponse respond(String text, TurnState state, ChatRequest request) {
        String shownSearch = Objects.requireNonNullElse(ChatStateValidator.searchText(request.search()), "");
        Set<FacetSelection> shownFacets = request.facets() == null ? Set.of() : Set.copyOf(request.facets());
        ProposeQueryInput currentQuery = state.currentQuery;
        JsonNode query = null;
        if (state.query != null) {
            // Same treatment on both sides, so a select the UI would add anyway, or a not:false the model left out, doesn't count as a
            // change.
            ProposeQueryInput emitted = state.query.mapPaths(state.conceptPaths::canonical).withFilterPathsSelected();
            boolean unchanged = currentQuery != null && ChatStateValidator.toJson(emitted.withoutFalseNots())
                .equals(ChatStateValidator.toJson(currentQuery.withFilterPathsSelected().withoutFalseNots()));
            query = unchanged ? null : ChatStateValidator.toJson(emitted);
        }
        List<FacetSelection> facets = null;
        if (state.facets != null) {
            facets = Set.copyOf(state.facets).equals(shownFacets) ? null : List.copyOf(state.facets);
        }
        String search = state.search == null || state.search.equals(shownSearch) ? null : state.search;
        String reply = ReplyText.cleaned(text, state.quotablePaths);
        if (!state.hasProposal() && replyShowsSearchResults(reply, state)) {
            String found = state.searches.lastMatchedSearchWithoutMisses();
            search = found == null || found.equals(shownSearch) ? null : found;
            List<FacetSelection> narrowing = state.searches.facetsForSearch(found);
            facets = narrowing == null || Set.copyOf(narrowing).equals(shownFacets) ? null : List.copyOf(narrowing);
        }
        if (reply == null || reply.isBlank()) {
            reply = query != null || facets != null || search != null ? ReplyText.PROPOSAL_ATTACHED_TEXT
                : state.toolOutputs.isEmpty() ? FALLBACK_TEXT : CONTINUE_TEXT;
        }
        return new ChatResponse(reply, query, facets, search);
    }

    /** Nothing was proposed, but the reply talks about variables a search found, so the table should show that search. */
    private static boolean replyShowsSearchResults(String reply, TurnState state) {
        boolean namesOneSearchsPaths = state.searches.matchedSearches() == 1 && ReplyText.namesKnownPath(reply, state.conceptPaths);
        return ReplyText.claimsScreenChanged(reply) || state.searches.lastSearchWasNarrowed() || namesOneSearchsPaths;
    }

    private ModelTurnResult callModel(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools, TurnStats stats) {
        long start = System.nanoTime();
        ModelTurnResult result;
        try {
            result = modelClient.send(systemPrompt, history, tools);
        } catch (ModelUnavailableException e) {
            // Distinct from a tool/MCP failure (see dispatchToolCalls), which is folded back into the
            // conversation and never reaches the HTTP layer -- the two must stay distinguishable.
            PicsureException unavailable = new PicsureException(
                HttpStatus.SERVICE_UNAVAILABLE, "model_unavailable", "The AI model is currently unavailable. Please try again."
            );
            unavailable.initCause(e);
            throw unavailable;
        }
        stats.addModelCall(result);
        log.info(
            "Model call: n={} durationMs={} done={} toolCalls={} textChars={} inputTokens={} outputTokens={}", stats.modelCalls,
            (System.nanoTime() - start) / 1_000_000, result.done(),
            LogSanitizer.clean(result.hasToolCalls() ? result.toolCalls().stream().map(RequestedToolCall::name).toList() : List.of()),
            result.text() == null ? 0 : result.text().length(), result.inputTokens(), result.outputTokens()
        );
        log.debug("Model call #{} text: {}", stats.modelCalls, LogSanitizer.clean(result.text()));
        return result;
    }

    private void dispatchToolCalls(
        List<RequestedToolCall> toolCalls, List<ConversationEntry> history, CallerContext caller, TurnState state, TurnStats stats
    ) {
        boolean stepFailed = false;
        for (RequestedToolCall call : toolCalls) {
            log.debug(
                "Tool call requested: name={} id={} {}", LogSanitizer.clean(call.name()), LogSanitizer.clean(call.id()),
                LogSanitizer.clean(call.argumentsJson())
            );
            long start = System.nanoTime();
            JsonNode arguments = readJson(call.argumentsJson());
            int runsBefore = state.codeRuns;
            state.cellOutcome = null;
            boolean analysisStep = WorkbenchTools.ANALYSIS_STEPS.contains(call.name());
            state.analysisStepCalled |= analysisStep;
            ToolResult result = state.toolsStopped ? ToolResult.failure(CAP_REACHED_RESULT)
                : analysisStep && stepFailed ? ToolResult.failure(EARLIER_STEP_FAILED_RESULT)
                    : withRepeatedFailureCheck(call, callToolSafely(call, arguments, caller, state), state);
            stats.codeRan |= state.codeRuns > runsBefore;
            stepFailed |= WorkbenchTools.DATA_STEPS.contains(call.name())
                && (result.error() || state.cellOutcome != null && state.cellOutcome != CellOutcome.SUCCEEDED);
            if (WorkbenchTools.RUN_CODE.equals(call.name()) && state.cellOutcome != null) {
                // Only a cell the kernel ran is kept, with how it ended. Its output is not: that is derived from patient data and nothing
                // reads it back. A workbench failure says nothing about the cell, so it keeps nothing.
                // The cell id goes with it so a later turn can name the cell in replaces, drop_cell or save_notebook.
                state.toolOutputs.add(
                    new ConversationTurn.ToolOutput(
                        call.name(), call.argumentsJson(),
                        state.cellOutcome.name().toLowerCase(Locale.ROOT) + " (cell_id: " + state.cells.getLast().cellId() + ")", call.id()
                    )
                );
            }
            if (!result.error()) {
                // Sandbox output teaches nothing about the dictionary, so it never feeds the path guard.
                if (!WorkbenchTools.NAMES.contains(call.name())) {
                    state.learnPathsFrom(call.name(), result.content());
                }
                // A cohort load is kept like a cell: only what the model was told (counts, column names, file name), so a later turn
                // replays that the load happened instead of a bare reply that reads as if it were done in words. An update is kept so the
                // model knows what it has already told the researcher, and what a paper's page shows so it need not look again. What a
                // chart shows is not: that is derived from patient data.
                if (
                    WorkbenchTools.KEPT_FOR_LATER_TURNS.contains(call.name())
                        || !ProposeQueryTool.NAME.equals(call.name()) && !WorkbenchTools.NAMES.contains(call.name())
                ) {
                    state.toolOutputs.add(new ConversationTurn.ToolOutput(call.name(), call.argumentsJson(), result.content(), call.id()));
                }
                if (SEARCH_CONCEPTS.equals(call.name())) {
                    state.searches.learn(arguments, readJson(result.content()));
                }
                // Either kind of count feeds it: the counted query is only proposed for the researcher to review, and the query service
                // applies their access to whatever they run.
                if (COUNTED_QUERY_TOOLS.contains(call.name())) {
                    state.learnCountedQuery(arguments);
                }
                if (LIST_FACETS.equals(call.name())) {
                    state.facetsListed = true;
                    state.knownFacets.learnFromListFacets(result.content());
                }
            }
            stats.addToolCall(call.name(), result);
            log.info(
                "Tool call: name={} id={} durationMs={} error={} chars={}", LogSanitizer.clean(call.name()), LogSanitizer.clean(call.id()),
                (System.nanoTime() - start) / 1_000_000, result.error(), result.content() == null ? 0 : result.content().length()
            );
            log.debug(
                "Tool result content: name={} id={} {}", LogSanitizer.clean(call.name()), LogSanitizer.clean(call.id()),
                WorkbenchTools.SANDBOX_OUTPUT.contains(call.name()) ? "(sandbox output is not logged)"
                    : LogSanitizer.clean(result.content())
            );
            history.add(new ToolResultEntry(call.id(), call.name(), result.content(), result.error()));
        }
    }

    /** Keyed by error text, not arguments: the looping retries vary their arguments while the error stays the same. */
    private static ToolResult withRepeatedFailureCheck(RequestedToolCall call, ToolResult result, TurnState state) {
        if (!result.error()) {
            return result;
        }
        int failures = state.failureCounts.merge(call.name() + "\n" + result.content(), 1, Integer::sum);
        // Asking about pictures has a limit of its own, and an analysis goes on without them, so a model that takes none must not lose its
        // other tools for asking.
        if (failures >= MAX_REPEATED_FAILURES && !ImageTools.NAMES.contains(call.name())) {
            state.toolsStopped = true;
            log.warn("Tool {} failed the same way {} times; stopping tool use for this turn", LogSanitizer.clean(call.name()), failures);
            return ToolResult.failure(REPEATED_FAILURE_STOP_RESULT);
        }
        return failures > 1 ? ToolResult.failure(result.content() + REPEATED_FAILURE_NOTE) : result;
    }

    /** gpt-oss uses guessed facets without calling list_facets; looking them up once lets the check run against real facets. */
    private void lookUpFacetsIfNeeded(JsonNode arguments, CallerContext caller, TurnState state) {
        JsonNode facets = arguments.path("facets");
        if (state.facetsListed || !facets.isArray() || facets.isEmpty()) {
            return;
        }
        state.facetsListed = true;
        String search = TermBalancedSearch.searchText(arguments);
        log.debug("Facets used but no list_facets ran this turn; looking them up");
        try {
            String lookup = JSON.createObjectNode().put("search", search == null ? "" : search).toString();
            ToolResult result = toolGateway.callTool(LIST_FACETS, lookup, caller);
            if (!result.error()) {
                state.knownFacets.learnFromListFacets(result.content());
                state.toolOutputs.add(new ConversationTurn.ToolOutput(LIST_FACETS, lookup, result.content()));
            }
        } catch (RuntimeException e) {
            // The model didn't make this call, so its failure isn't reported as the model's; unknown facets are then refused as usual.
            log.warn(
                "Facet lookup failed; checking the proposal's facets against what is already known: {}",
                LogSanitizer.clean(ErrorSummary.of(e))
            );
        }
    }

    /** @return the refusal, or null when every facet is known */
    private ToolResult refuseUnknownFacets(JsonNode arguments, CallerContext caller, TurnState state) {
        List<FacetSelection> facets = FacetSelection.listedIn(arguments);
        if (facets.isEmpty()) {
            return null;
        }
        lookUpFacetsIfNeeded(arguments, caller, state);
        FacetSelection unknown = state.knownFacets.firstUnknownIn(facets);
        return unknown == null ? null : ToolResult.failure(ProposeQueryTool.unknownFacetMessage(unknown, state.knownFacets));
    }

    static JsonNode readJson(String json) {
        try {
            return json == null ? MissingNode.getInstance() : JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return MissingNode.getInstance();
        }
    }

    /** Given an empty category list, the model has invented studies and counts; a note in the result itself stops that. */
    private static ToolResult withNoCategoriesNote(ToolResult result) {
        if (result.error() || result.content() == null) {
            return result;
        }
        if (
            readJson(result.content()) instanceof ObjectNode object && object.path("categories").isArray()
                && object.path("categories").isEmpty()
        ) {
            object.put(
                "note",
                "There are no categories, studies or data types to browse by. Do not invent any or show a list of them. "
                    + "Tell the researcher there are none, and call propose_query with a search for what they asked about instead."
            );
            return ToolResult.success(object.toString());
        }
        return result;
    }

    /** A tool/MCP failure never crashes the turn -- it becomes a normal, model-visible error result. */
    private ToolResult callToolSafely(RequestedToolCall call, JsonNode arguments, CallerContext caller, TurnState state) {
        try {
            if (isExcluded(call.name(), caller)) {
                return ToolResult.failure("Unknown tool: " + call.name());
            }
            if (WorkbenchTools.NAMES.contains(call.name())) {
                // Before the concept-path guards: model-written code may hold anything, and is not a dictionary lookup.
                return state.workbenchOffered && workbenchTools != null ? workbenchTools.call(call.name(), arguments, caller, state)
                    : ToolResult.failure("Unknown tool: " + call.name());
            }
            // A concept path the model was never shown is invented (small models copy the placeholder paths in tool examples), and
            // would run against nothing or be proposed to the researcher. Refuse it so the model searches first.
            // Arguments that don't parse can't be checked, so they are refused too rather than slipping past the guard.
            if (ConceptPaths.isMalformed(call.argumentsJson())) {
                return ToolResult.failure(
                    "The arguments for " + call.name() + " are not valid JSON. Backslashes in a conceptPath must be escaped as \\\\ in "
                        + "JSON. Call the tool again with valid JSON arguments."
                );
            }
            String unseenPath = state.conceptPaths.firstUnseenIn(call.argumentsJson());
            if (unseenPath != null) {
                return ToolResult.failure(
                    "Unknown concept path: " + unseenPath + ". A conceptPath must come from a search_concepts or get_concept result in "
                        + "this conversation, exactly as returned. Call search_concepts first, wait for its results, then use a path from them."
                );
            }
            // HPDS matches paths by exact key, so a backslash variant the guard accepted goes out as the path the search returned.
            String forwarded = state.conceptPaths.canonicalize(call.argumentsJson());
            if (ProposeQueryTool.NAME.equals(call.name())) {
                lookUpFacetsIfNeeded(arguments, caller, state);
                ProposeQueryTool.Outcome outcome = proposeQueryTool.propose(forwarded, state.knownFacets, state.queryLocked);
                return outcome.proposal() == null ? outcome.result() : ProposalRules.apply(outcome.proposal(), state);
            }
            if (SEARCH_CONCEPTS.equals(call.name())) {
                ToolResult unknownFacet = refuseUnknownFacets(arguments, caller, state);
                if (unknownFacet != null) {
                    return unknownFacet;
                }
                ToolResult balanced = TermBalancedSearch.search(forwarded, json -> toolGateway.callTool(SEARCH_CONCEPTS, json, caller));
                if (balanced != null) {
                    return balanced;
                }
            }
            ToolResult result = toolGateway.callTool(call.name(), forwarded, caller);
            return LIST_FACETS.equals(call.name()) ? withNoCategoriesNote(result) : result;
        } catch (RuntimeException e) {
            log.warn(
                "Tool call failed: name={} id={} error={}", LogSanitizer.clean(call.name()), LogSanitizer.clean(call.id()),
                LogSanitizer.clean(ErrorSummary.of(e))
            );
            log.debug("Failed tool call, full error", e);
            return ToolResult.failure("The " + call.name() + " lookup failed: " + e.getMessage());
        }
    }
}
