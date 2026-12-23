package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import edu.harvard.hms.dbmi.avillach.ai.chat.ConversationTurn.ToolOutput;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.AssistantToolCallEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.UserEntry;

/**
 * What a turn takes from the earlier turns of its conversation. The model sees each earlier message and reply, not the lookups behind them:
 * turns already take up to 38k input tokens, and replaying every result would multiply that. Only a turn that was cut off has its lookups
 * shown, to the turn that continues it. The stored results instead rebuild what the guards have seen, so a path or facet an earlier lookup
 * returned can be used again without searching for it. If follow-ups keep searching again for results the model can no longer see, adding a
 * short digest of each result in {@link #entries} is the next step.
 */
final class EarlierTurns {

    private static final String OUTPUT_NOT_KEPT = ". Its output is not kept; run code again to see any result.";

    private static final Pattern NUMBERED_BY_FUNCTION = Pattern.compile("functions\\.[a-zA-Z0-9_-]+:\\d+");

    /** Most characters of earlier lookups shown again (about 25,000 tokens), the latest first, so cut-off turns in a row stay readable. */
    static final int MAX_REPLAYED_CHARS = 100_000;

    private EarlierTurns() {}

    /**
     * @param paper the paper the current message was sent with, or null. Its text goes with the oldest message sent with it: the one after
     *        it was attached, or once that has been trimmed, the next. So earlier replies do not look as if they ignored it
     * @return each turn's message and reply, oldest first, for the model to read before the current message
     */
    static List<ConversationEntry> entries(List<ConversationTurn> turns, Paper paper) {
        List<ConversationEntry> entries = new ArrayList<>();
        ConversationTurn carrier = turns.stream().filter(turn -> sentWith(turn, paper)).findFirst().orElse(null);
        Set<ToolOutput> lookups = lookupsToRepeat(turns);
        int runs = 0;
        for (ConversationTurn turn : turns) {
            entries.add(new UserEntry(turn == carrier ? PaperPrompt.before(paper, turn.message()) : turn.message()));
            // Without its run_code calls a turn reads as code "run" by replying in words, and the model copies that instead of running it.
            List<RequestedToolCall> calls = new ArrayList<>();
            List<ConversationEntry> results = new ArrayList<>();
            for (ToolOutput output : turn.toolResults()) {
                boolean code = WorkbenchTools.RUN_CODE.equals(output.toolName());
                if (code || WorkbenchTools.KEPT_FOR_LATER_TURNS.contains(output.toolName()) || lookups.contains(output)) {
                    RequestedToolCall call = new RequestedToolCall(replayedId(output, runs++), output.toolName(), output.argumentsJson());
                    calls.add(call);
                    results.add(new ToolResultEntry(call.id(), call.name(), code ? output.content() + OUTPUT_NOT_KEPT : output.content()));
                }
            }
            if (!calls.isEmpty()) {
                entries.add(new AssistantToolCallEntry(null, calls));
                entries.addAll(results);
            }
            entries.add(new AssistantToolCallEntry(turn.reply(), List.of()));
        }
        return entries;
    }

    /**
     * The model's own id is not reused, because Kimi numbers its calls from 0 again each turn. But it copies the style of the ids it is
     * shown, and Bedrock answers with no content at all when its id is not {@code functions.<tool>:<number>}. Claude refuses the dot and
     * colon, so only a model that wrote such an id sees one.
     *
     * @param index how many calls are replayed before this one
     */
    private static String replayedId(ToolOutput output, int index) {
        boolean numberedByFunction = output.callId() != null && NUMBERED_BY_FUNCTION.matcher(output.callId()).matches();
        return numberedByFunction ? "functions." + output.toolName() + ":" + index : "earlier-" + (index + 1);
    }

    /**
     * @return the lookups of the cut-off turns the conversation ends with, for the turn that continues them; the latest ones when they come
     *         to more than {@link #MAX_REPLAYED_CHARS}, and none once a turn has finished
     */
    private static Set<ToolOutput> lookupsToRepeat(List<ConversationTurn> turns) {
        Set<ToolOutput> lookups = new HashSet<>();
        int chars = 0;
        for (ConversationTurn turn : turns.reversed()) {
            if (!turn.unfinished()) {
                break;
            }
            for (ToolOutput output : turn.toolResults().reversed()) {
                if (WorkbenchTools.NAMES.contains(output.toolName())) {
                    continue;
                }
                chars += output.argumentsJson().length() + output.content().length();
                if (chars > MAX_REPLAYED_CHARS) {
                    return lookups;
                }
                lookups.add(output);
            }
        }
        return lookups;
    }

    /** @return whether one of the turns was sent with the paper, so {@link #entries} already shows its text */
    static boolean anySentWith(List<ConversationTurn> turns, Paper paper) {
        return turns.stream().anyMatch(turn -> sentWith(turn, paper));
    }

    private static boolean sentWith(ConversationTurn turn, Paper paper) {
        return paper != null && paper.id().equals(turn.paperId());
    }

    /**
     * What the researcher took off their screen by hand: filters and selected variables the last query the service sent them had, but the
     * request's query no longer does. Told only that their screen lacks them, the model added a filter back because an earlier message had
     * asked for it.
     *
     * @param current the request's validated query, or null
     * @return e.g. {@code filters on `\a\`; selected variables `\a\`}, or null when nothing was removed or no query was ever sent
     */
    static String removedByHand(List<ConversationTurn> turns, ProposeQueryInput current, int maxFilters) {
        Removed removed = removed(turns, current, maxFilters);
        List<String> parts = new ArrayList<>();
        if (!removed.filters().isEmpty()) {
            parts.add("filters on " + backticked(removed.filters()));
        }
        if (!removed.selected().isEmpty()) {
            parts.add("selected variables " + backticked(removed.selected()));
        }
        return parts.isEmpty() ? null : String.join("; ", parts);
    }

    /**
     * @param turns the conversation's earlier turns
     * @param current the request's validated query, or null
     * @return every path {@link #removedByHand} names, filters and selected variables together, normalized; empty when none
     */
    static Set<String> removedPathsByHand(List<ConversationTurn> turns, ProposeQueryInput current, int maxFilters) {
        Removed removed = removed(turns, current, maxFilters);
        Set<String> paths = new LinkedHashSet<>(removed.filters());
        paths.addAll(removed.selected());
        return paths;
    }

    private record Removed(Set<String> filters, Set<String> selected) {
    }

    private static Removed removed(List<ConversationTurn> turns, ProposeQueryInput current, int maxFilters) {
        JsonNode sent = null;
        for (ConversationTurn turn : turns) {
            sent = turn.sentQuery() != null ? turn.sentQuery() : sent;
        }
        if (sent == null || (current != null && current.exceedsSizeLimit(maxFilters))) {
            return new Removed(Set.of(), Set.of());
        }
        JsonNode now = current == null ? MissingNode.getInstance() : ChatStateValidator.toJson(current);
        Set<String> filters = filterPaths(sent.path("phenotypicClause"));
        filters.removeAll(filterPaths(now.path("phenotypicClause")));
        Set<String> selected = selectPaths(sent);
        selected.removeAll(selectPaths(now));
        return new Removed(filters, selected);
    }

    private static Set<String> filterPaths(JsonNode clause) {
        Set<String> paths = new LinkedHashSet<>();
        if (clause.path("conceptPath").isTextual()) {
            paths.add(ConceptPaths.normalize(clause.path("conceptPath").textValue()));
        }
        clause.path("phenotypicClauses").forEach(child -> paths.addAll(filterPaths(child)));
        return paths;
    }

    private static Set<String> selectPaths(JsonNode query) {
        Set<String> paths = new LinkedHashSet<>();
        query.path("select").forEach(path -> {
            if (path.isTextual()) {
                paths.add(ConceptPaths.normalize(path.textValue()));
            }
        });
        return paths;
    }

    private static String backticked(Set<String> paths) {
        return paths.stream().map(path -> "`" + path + "`").collect(Collectors.joining(", "));
    }

    /**
     * Carries over only what describes the dictionary: paths, facets, and which terms matched something or nothing. What describes one
     * turn's reply (the counted query, the searches that matched, whether facets were looked up, repeated failures) starts fresh, so
     * nothing is proposed in a later turn because of an earlier one.
     */
    static void learnInto(TurnState state, List<ConversationTurn> turns) {
        for (ConversationTurn turn : turns) {
            for (ToolOutput output : turn.toolResults()) {
                // Sandbox output is untrusted: it teaches the guards nothing.
                if (WorkbenchTools.NAMES.contains(output.toolName())) {
                    continue;
                }
                state.learnPathsFrom(output.toolName(), output.content());
                if (ToolUseLoopService.SEARCH_CONCEPTS.equals(output.toolName())) {
                    JsonNode arguments = ToolUseLoopService.readJson(output.argumentsJson());
                    // A miss under a facet says nothing about the search once the researcher clears it, but a hit still does.
                    boolean narrowed = !FacetSelection.listedIn(arguments).isEmpty();
                    state.searches.learnTermMatches(arguments, ToolUseLoopService.readJson(output.content()), narrowed);
                }
                if (ToolUseLoopService.LIST_FACETS.equals(output.toolName())) {
                    state.knownFacets.learnFromListFacets(output.content());
                }
            }
        }
    }
}
