package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;

/** What one chat turn has learned and accepted so far. A later proposal replaces an earlier one only for the parts it sends. */
final class TurnState {

    /**
     * Concept paths seen in the request or in a tool result other than a cross count's; only these may be used or proposed. A cross count's
     * cells can be internal consent paths the open channel put in, so they never reach a tool call or a proposal.
     */
    final ConceptPaths conceptPaths = new ConceptPaths();
    /** Every concept path seen in the request or in any tool result, cross counts included: the paths a reply may name. */
    final ConceptPaths quotablePaths = new ConceptPaths();

    /**
     * Records the paths in a tool result: always as quotable, and as usable unless it is a cross count's.
     *
     * @param tool the tool that returned the result
     * @param content the result content
     */
    void learnPathsFrom(String tool, String content) {
        quotablePaths.learnFrom(content);
        if (ToolUseLoopService.teachesPaths(tool)) {
            conceptPaths.learnFrom(content);
        }
        if (ToolUseLoopService.SEARCH_GENES.equals(tool)) {
            for (JsonNode match : ToolUseLoopService.readJson(content).path("genes")) {
                if (match.path("gene").isTextual()) {
                    knownGenes.add(match.path("gene").textValue());
                }
                match.path("similar").forEach(gene -> knownGenes.add(gene.asText()));
            }
        }
    }

    /** Every gene a search_genes result has named, as the data spells it; only these may be loaded. */
    private final Set<String> knownGenes = new LinkedHashSet<>();

    /** @return the gene as the data spells it, or empty when no search_genes result has named it */
    Optional<String> knownGene(String name) {
        return knownGenes.contains(name) ? Optional.of(name) : knownGenes.stream().filter(name::equalsIgnoreCase).findFirst();
    }

    /** Facets seen in the request or in a list_facets result; only these may be used or proposed. */
    final KnownFacets knownFacets = new KnownFacets();
    final SearchHistory searches = new SearchHistory();
    /** Each tool's failures, keyed by tool name and exact error text. */
    final Map<String, Integer> failureCounts = new HashMap<>();
    /** The query the request arrived with, or null. */
    final ProposeQueryInput currentQuery;
    /** The search text the request arrived with, or null. */
    String currentSearch;
    /** Whether the model was already asked to confirm a selection on an empty screen ({@link ProposalRules#CONFIRM_SELECTION}). */
    boolean selectionConfirmAsked;

    /** The most filters the model may propose, from {@link ProposeQueryTool#maxFilters}. */
    int maxFilters = ProposeQueryInput.DEFAULT_MAX_FILTERS;

    /** Whether the researcher's query was too large to show the model, so it may not propose a query. */
    boolean queryLocked;

    /** The accepted proposal so far; each part null until a proposal sends it. */
    ProposeQueryInput query;
    List<FacetSelection> facets;
    String search;

    /** Whether list_facets has run this turn, called by the model or looked up by the loop. */
    boolean facetsListed;
    /** Set once a tool fails the same way too often; later tool calls are answered without running. */
    boolean toolsStopped;
    /** Paths the researcher took off their screen by hand ({@link EarlierTurns#removedPathsByHand}); normalized. */
    Set<String> removedByHand = Set.of();
    /** Whether the model was already asked to confirm a proposal that brings back {@link #removedByHand} paths; asked at most once. */
    boolean removedRepairAsked;
    /** Whether the model was already asked to fix unknown paths in its reply; asked at most once. */
    boolean pathRepairAsked;
    /** Whether the model was already asked to fix a reply claiming the selected variables changed; asked at most once. */
    boolean selectionRepairAsked;
    /** Whether this turn called a tool that runs code or loads data, so a reply that says it ran something has a call behind it. */
    boolean asksAboutEarlierCode;
    boolean analysisStepCalled;
    boolean codeClaimRepairAsked;
    /** Every successful dictionary lookup this turn, kept with the conversation so later turns can rebuild what it showed. */
    final List<ConversationTurn.ToolOutput> toolOutputs = new ArrayList<>();
    /** Who owns the conversation, and so the workbench session ({@link CallerContext#owner()} of the original caller). */
    String owner;
    /** The paper the message was sent with, or null. */
    Paper paper;
    /** The conversation this turn belongs to, which has its own kernel in the owner's workbench session. */
    String conversationId;
    /** Whether this turn is on the workbench endpoint, so run_code and describe_data are offered. */
    boolean workbenchOffered;
    /** run_code calls made this turn, counted against the per-turn cap. */
    int codeRuns;
    /** Whether a run was refused because {@link #codeRuns} had reached the cap, so the researcher is offered to continue. */
    boolean runRefusedAtLimit;
    /** Pictures asked about this turn, charts and paper pages together, counted against the per-turn cap. */
    int imageRequests;
    /** The cells of a report this turn finished and checked; changing one would put the report out of date. Empty when there is none. */
    Set<String> checkedReportCells = Set.of();
    /** Whether save_report has asked about numbers no result shows. It asks once: a figure worked out from others is fine. */
    boolean askedAboutReportNumbers;
    /** How the latest run_code cell ended, set by the workbench tools; null if it did not reach the workbench or the workbench failed. */
    CellOutcome cellOutcome;
    /** The browser's view reference for each run this turn, in order. References only, never view content. */
    final List<String> viewRefs = new ArrayList<>();
    /** Each run_code cell this turn, in run order: the model's code and how it ended, never output. */
    final List<CellEntry> cells = new ArrayList<>();
    /** What the browser sees of this turn while it runs. Never null; the loop puts the turn's own here. */
    TurnProgress progress = new TurnProgress();
    /** The cohorts this turn loaded, in order: counts from the loaded file only, never what the model said. */
    final List<CohortLoad> cohortLoads = new ArrayList<>();
    /** load_cohort and load_variants calls this turn that reached the gateway, failed or not, counted against the per-turn cap. */
    int cohortLoadAttempts;
    /** The messages sent to the researcher this turn with update_user, in order. */
    final List<TurnUpdate> updates = new ArrayList<>();
    /** The query of the latest successful count_participants or authorized_count_participants call, or null. */
    JsonNode lastCountedQuery;

    /** @param currentQuery the query the request arrived with, or null */
    TurnState(ProposeQueryInput currentQuery) {
        this.currentQuery = currentQuery;
    }

    /** @param arguments a successful single count call's arguments */
    void learnCountedQuery(JsonNode arguments) {
        if (arguments.path("query").isObject()) {
            lastCountedQuery = arguments.path("query");
        }
    }

    /** @return whether any part of a proposal has been accepted this turn */
    boolean hasProposal() {
        return query != null || facets != null || search != null;
    }

    /** @param proposal a checked proposal; its non-null parts replace what was accepted before */
    void accept(ProposeQueryTool.Proposal proposal) {
        query = proposal.query() != null ? proposal.query() : query;
        facets = proposal.facets() != null ? proposal.facets() : facets;
        search = proposal.search() != null ? proposal.search() : search;
    }
}
