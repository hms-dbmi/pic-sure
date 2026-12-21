package edu.harvard.hms.dbmi.avillach.ai.chat;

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

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(first, second));

        assertEquals(4, entries.size(), entries.toString());
        assertEquals("find age", ((ConversationEntry.UserEntry) entries.get(0)).text());
        ConversationEntry.AssistantToolCallEntry reply = (ConversationEntry.AssistantToolCallEntry) entries.get(1);
        assertEquals("Found age", reply.text());
        assertTrue(reply.toolCalls().isEmpty());
        assertEquals("and sex?", ((ConversationEntry.UserEntry) entries.get(2)).text());
        assertEquals("Found sex", ((ConversationEntry.AssistantToolCallEntry) entries.get(3)).text());
        assertTrue(EarlierTurns.entries(List.of()).isEmpty());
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

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(ran));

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

        List<ConversationEntry> entries = EarlierTurns.entries(List.of(load));

        assertEquals(4, entries.size(), entries.toString());
        assertEquals("load_cohort", ((ConversationEntry.AssistantToolCallEntry) entries.get(1)).toolCalls().get(0).name());
        assertEquals(loaded, ((ConversationEntry.ToolResultEntry) entries.get(2)).content());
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
}
