package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.Arrays;
import java.util.List;

import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EarlierTurnsTest {
    private static final int MAX = ProposeQueryInput.DEFAULT_MAX_FILTERS;


    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String SEX =
        "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demo\\\\sex\\\\\",\"values\":[\"female\"]}";
    private static final String AGE = "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\demo\\\\age\\\\\",\"min\":40}";

    private static JsonNode json(String text) throws Exception {
        return JSON.readTree(text);
    }

    private static ConversationTurn sent(String query) throws Exception {
        return new ConversationTurn("hi", "ok", List.of(), query == null ? null : json(query));
    }

    /** The request's query, validated as the loop does. */
    private static ProposeQueryInput onScreen(String query) throws Exception {
        return ChatStateValidator.requireValid(new ChatRequest("hi", "c", "r", json(query), null, null));
    }

    private static final String BOTH =
        "{\"select\":[\"\\\\demo\\\\sex\\\\\",\"\\\\demo\\\\age\\\\\"],\"phenotypicClause\":{\"operator\":\"AND\","
            + "\"phenotypicClauses\":[" + SEX + "," + AGE + "]}}";

    @Test
    void aFilterAndVariableTheResearcherRemovedAreNamed() throws Exception {
        String ageOnly = "{\"select\":[\"\\\\demo\\\\age\\\\\"],\"phenotypicClause\":" + AGE + "}";

        assertEquals(
            "filters on `\\demo\\sex\\`; selected variables `\\demo\\sex\\`",
            EarlierTurns.removedByHand(List.of(sent(BOTH)), onScreen(ageOnly), MAX)
        );
    }

    @Test
    void aClearedQueryNamesEverythingTheLastSentQueryHad() throws Exception {
        assertEquals(
            "filters on `\\demo\\sex\\`, `\\demo\\age\\`; selected variables `\\demo\\sex\\`, `\\demo\\age\\`",
            EarlierTurns.removedByHand(List.of(sent(BOTH)), null, MAX)
        );
    }

    @Test
    void nothingIsNamedWhenTheScreenStillHasTheSentQueryOrNoneWasSent() throws Exception {
        assertNull(EarlierTurns.removedByHand(List.of(sent(BOTH)), onScreen(BOTH), MAX));
        assertNull(EarlierTurns.removedByHand(List.of(sent(null)), null, MAX));
        assertNull(EarlierTurns.removedByHand(List.of(), null, MAX));
    }

    @Test
    void onlyTheLatestSentQueryCounts() throws Exception {
        String ageOnly = "{\"select\":[\"\\\\demo\\\\age\\\\\"],\"phenotypicClause\":" + AGE + "}";

        // The second turn removed SEX itself, and a turn that sent nothing does not reset what was last sent.
        assertNull(EarlierTurns.removedByHand(List.of(sent(BOTH), sent(ageOnly), sent(null)), onScreen(ageOnly), MAX));
    }

    @Test
    void theModelSeesEachEarlierMessageAndFinalReplyAndNoLookups() throws Exception {
        ConversationTurn first = new ConversationTurn(
            "find age", "Found age", List.of(new ConversationTurn.ToolOutput("search_concepts", "{}", "{\"concepts\":[]}")), null
        );
        ConversationTurn second = new ConversationTurn("and sex?", "Found sex", List.of(), null);

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(first, second), null);

        assertEquals(4, entries.size(), entries.toString());
        assertEquals("find age", ((ConversationEntry.UserEntry) entries.get(0)).text());
        ConversationEntry.AssistantToolCallEntry reply = (ConversationEntry.AssistantToolCallEntry) entries.get(1);
        assertEquals("Found age", reply.text());
        assertTrue(reply.toolCalls().isEmpty());
        assertEquals("and sex?", ((ConversationEntry.UserEntry) entries.get(2)).text());
        assertEquals("Found sex", ((ConversationEntry.AssistantToolCallEntry) entries.get(3)).text());
        assertTrue(EarlierTurns.entries(List.of(), null).isEmpty());
    }

    @Test
    void anEarlierTurnThatRanCodeIsReplayedWithItsRunCodeCallsBeforeTheReply() {
        String code = "{\"language\":\"python\",\"code\":\"x = 1\"}";
        ConversationTurn ran = new ConversationTurn(
            "run it", "It ran.",
            List.of(
                new ConversationTurn.ToolOutput("search_concepts", "{}", "{\"concepts\":[]}"),
                new ConversationTurn.ToolOutput("run_code", code, "succeeded (cell_id: c1)"),
                new ConversationTurn.ToolOutput("run_code", code, "errored (cell_id: c2)")
            ), null
        );

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(ran), null);

        assertEquals(5, entries.size(), entries.toString());
        List<RequestedToolCall> calls = ((ConversationEntry.AssistantToolCallEntry) entries.get(1)).toolCalls();
        assertEquals(List.of("run_code", "run_code"), calls.stream().map(RequestedToolCall::name).toList());
        assertEquals(code, calls.get(0).argumentsJson());
        assertNotEquals(calls.get(0).id(), calls.get(1).id());
        ConversationEntry.ToolResultEntry second = (ConversationEntry.ToolResultEntry) entries.get(3);
        assertEquals(calls.get(1).id(), second.toolCallId());
        assertTrue(second.content().startsWith("errored (cell_id: c2)"), second.content());
        assertTrue(second.content().contains("output is not kept"), second.content());
        assertEquals("It ran.", ((ConversationEntry.AssistantToolCallEntry) entries.get(4)).text());
    }

    @Test
    void anEarlierCohortLoadIsReplayedWithItsResultAndNoNoteAboutOutput() {
        String loaded = "{\"untrusted_sandbox_output\":{\"rows\":3,\"columns\":2}}";
        ConversationTurn load = new ConversationTurn(
            "load age", "Loaded.", List.of(new ConversationTurn.ToolOutput("load_cohort", "{\"select\":[]}", loaded)), null
        );

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(load), null);

        assertEquals(4, entries.size(), entries.toString());
        assertEquals("load_cohort", ((ConversationEntry.AssistantToolCallEntry) entries.get(1)).toolCalls().get(0).name());
        assertEquals(loaded, ((ConversationEntry.ToolResultEntry) entries.get(2)).content());
    }

    @Test
    void aLaterTurnSeesTheEarlierUpdates() {
        String update = "{\"message\":\"Loading `\\\\demo\\\\age\\\\` for 40 people.\"}";
        ConversationTurn updated = new ConversationTurn(
            "reproduce it", "Done.",
            List.of(
                new ConversationTurn.ToolOutput("update_user", update, "Sent."),
                new ConversationTurn.ToolOutput("load_cohort", "{}", "{\"rows\":3}")
            ), null
        );

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(updated), null);

        List<RequestedToolCall> calls = ((ConversationEntry.AssistantToolCallEntry) entries.get(1)).toolCalls();
        assertEquals(List.of("update_user", "load_cohort"), calls.stream().map(RequestedToolCall::name).toList());
        assertEquals(update, calls.getFirst().argumentsJson());
        assertEquals("Sent.", ((ConversationEntry.ToolResultEntry) entries.get(2)).content());

        TurnState state = new TurnState(null);
        EarlierTurns.learnInto(state, List.of(updated));
        assertFalse(state.conceptPaths.isKnown("\\demo\\age\\"), "the model's own words teach no path");
    }

    @Test
    void storedLookupsRebuildPathsFacetsAndUnmatchedTerms() {
        TurnState state = new TurnState(null);
        ConversationTurn search = new ConversationTurn(
            "hi", "ok",
            List.of(
                new ConversationTurn.ToolOutput(
                    ToolUseLoopService.SEARCH_CONCEPTS, "{\"search\":\"age\"}", "{\"concepts\":[{\"conceptPath\":\"\\\\demo\\\\age\\\\\"}]}"
                ),
                new ConversationTurn.ToolOutput(
                    ToolUseLoopService.LIST_FACETS, "{}", "{\"categories\":[{\"name\":\"study\",\"facets\":[{\"name\":\"demo\"}]}]}"
                )
            ), null
        );

        EarlierTurns.learnInto(state, List.of(search));

        assertTrue(state.conceptPaths.isKnown("\\demo\\age\\"));
        assertTrue(state.knownFacets.isKnown(new FacetSelection("study", "demo")));
        assertFalse(state.knownFacets.isKnown(new FacetSelection("study", "other")));
        assertFalse(state.conceptPaths.isKnown("\\demo\\sex\\"));
    }

    @Test
    void anEarlierCrossCountsPathsMayBeQuotedButNotUsed() {
        TurnState state = new TurnState(null);
        ConversationTurn counted = new ConversationTurn(
            "per study?", "ok",
            List.of(
                new ConversationTurn.ToolOutput(
                    "cross_count", "{\"resultType\":\"CROSS_COUNT\",\"query\":{}}",
                    "{\"cells\":[{\"conceptPath\":\"\\\\_studies_consents\\\\phs000001\\\\\",\"count\":40}]}"
                )
            ), null
        );

        EarlierTurns.learnInto(state, List.of(counted));

        assertFalse(state.conceptPaths.isKnown("\\_studies_consents\\phs000001\\"));
        assertTrue(state.quotablePaths.isKnown("\\_studies_consents\\phs000001\\"));
    }

    @Test
    void aMissUnderAFacetIsNotCarriedIntoLaterTurns() {
        TurnState state = new TurnState(null);
        ConversationTurn narrowed = new ConversationTurn(
            "hi", "ok",
            List.of(
                new ConversationTurn.ToolOutput(
                    ToolUseLoopService.SEARCH_CONCEPTS,
                    "{\"search\":\"creatinine\",\"facets\":[{\"category\":\"study\",\"name\":\"demo\"}]}", "{\"concepts\":[],\"total\":0}"
                )
            ), null
        );

        EarlierTurns.learnInto(state, List.of(narrowed));

        assertTrue(state.searches.splitUnmatched("creatinine").dropped().isEmpty());
    }

    /** A turn that was cut off after one search, whose result is the given text. */
    private static ConversationTurn cutOff(String message, String result) {
        return new ConversationTurn(
            message, "say continue", List.of(new ConversationTurn.ToolOutput("search_concepts", "{}", result)), null, null, true
        );
    }

    private static String shown(ConversationTurn... turns) {
        return EarlierTurns.entries(List.of(turns), null).toString();
    }

    @Test
    void cutOffTurnsShowTheirLookupsUntilATurnFinishes() {
        ConversationTurn finished = new ConversationTurn("done?", "yes", List.of(), null);

        String both = shown(cutOff("one", "FIRST"), cutOff("continue", "SECOND"));
        String after = shown(cutOff("one", "FIRST"), finished);

        assertTrue(both.contains("FIRST") && both.contains("SECOND"), both);
        assertFalse(after.contains("FIRST"), after);
    }

    @Test
    void theLatestLookupsAreShownWhenCutOffTurnsHoldTooManyToRepeat() {
        String big = "x".repeat(EarlierTurns.MAX_REPLAYED_CHARS - 100);

        String shown = shown(cutOff("one", "FIRST" + big), cutOff("continue", "SECOND" + big));

        assertTrue(shown.contains("SECOND"));
        assertFalse(shown.contains("FIRST"));
    }

    private static List<String> replayedCallIds(String... modelIds) {
        List<ConversationTurn.ToolOutput> cells = Arrays.stream(modelIds)
            .map(id -> new ConversationTurn.ToolOutput(WorkbenchTools.RUN_CODE, "{\"code\":\"1\"}", "succeeded (cell_id: c1)", id))
            .toList();
        List<ConversationTurn> turns = cells.stream().map(cell -> new ConversationTurn("run it", "Done.", List.of(cell), null)).toList();
        List<ConversationEntry> entries = EarlierTurns.entries(turns, null);
        List<String> calls = entries.stream().filter(ConversationEntry.AssistantToolCallEntry.class::isInstance)
            .flatMap(entry -> ((ConversationEntry.AssistantToolCallEntry) entry).toolCalls().stream()).map(RequestedToolCall::id).toList();
        List<String> results = entries.stream().filter(ConversationEntry.ToolResultEntry.class::isInstance)
            .map(entry -> ((ConversationEntry.ToolResultEntry) entry).toolCallId()).toList();
        assertEquals(calls, results, "each result answers its call");
        return calls;
    }

    @Test
    void aModelThatNumbersItsCallsByFunctionSeesItsEarlierCallsNumberedTheSameWay() {
        // Kimi restarts at 0 each turn, so its own ids would repeat. Any other style is copied by the model, and Bedrock drops the call.
        assertEquals(
            List.of("functions.run_code:0", "functions.run_code:1"), replayedCallIds("functions.run_code:0", "functions.run_code:0")
        );
    }

    @Test
    void anyOtherModelSeesPlainIdsThatEveryModelAccepts() {
        assertEquals(List.of("earlier-1", "earlier-2", "earlier-3"), replayedCallIds("tooluse_abc", null, "functions.other tool:0"));
    }

    @Test
    void aLaterTurnSeesWhichReportSectionsWereSavedButNotTheResultsReadForThem() {
        String saved = "{\"sections\":[{\"section\":\"methods\",\"items\":[{\"markdown\":\"m\"}]}]}";

        assertTrue(WorkbenchTools.KEPT_FOR_LATER_TURNS.contains("save_report"));
        assertFalse(WorkbenchTools.KEPT_FOR_LATER_TURNS.contains("read_results"));

        ConversationTurn cutOff = new ConversationTurn(
            "write a report", "I stopped.", List.of(new ConversationTurn.ToolOutput("save_report", saved, "{\"still_to_write\":[]}")), null
        );
        List<ConversationEntry> entries = EarlierTurns.entries(List.of(cutOff), null);
        assertEquals(saved, ((ConversationEntry.AssistantToolCallEntry) entries.get(1)).toolCalls().getFirst().argumentsJson());
    }
}
