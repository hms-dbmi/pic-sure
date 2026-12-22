package edu.harvard.hms.dbmi.avillach.ai.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;

class TermBalancedSearchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A concept as the OR search returns it: its path and the terms that matched it. */
    private static String concept(String path, String... terms) {
        return "{\"conceptPath\":\"" + path + "\",\"type\":\"continuous\",\"matchedTerms\":[\"" + String.join("\",\"", terms) + "\"]}";
    }

    /** One page of an OR search; {@code termTotals} is the JSON object of per-term totals. */
    private static String page(int total, String termTotals, String... concepts) {
        return "{\"terms\":[],\"page\":0,\"pageSize\":50,\"total\":" + total + ",\"concepts\":[" + String.join(",", concepts)
            + "],\"termTotals\":" + termTotals + "}";
    }

    /** Answers each page number with the page given for it, and an empty page past those. */
    private static Function<String, ToolResult> pages(List<String> calls, String... byPage) {
        return arguments -> {
            calls.add(arguments);
            try {
                int number = JSON.readTree(arguments).path("page").asInt();
                return ToolResult.success(number < byPage.length ? byPage[number] : page(0, "{}"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static List<String> newCalls() {
        return Collections.synchronizedList(new ArrayList<>());
    }

    @Test
    void aTermWithManyMatchesCannotCrowdOutAnotherTermOnTheFirstPage() throws Exception {
        String[] concepts = new String[42];
        for (int i = 0; i < 40; i++) {
            concepts[i] = concept("\\\\s\\\\smoking " + i + "\\\\", "smoking");
        }
        concepts[40] = concept("\\\\a\\\\drink per day\\\\", "alcohol use");
        concepts[41] = concept("\\\\a\\\\days drink in year\\\\", "alcohol use");
        List<String> calls = newCalls();

        ToolResult merged = TermBalancedSearch.search(
            "{\"search\":\"smoking | alcohol use\",\"pageSize\":25}", pages(calls, page(42, "{\"smoking\":40,\"alcohol use\":2}", concepts))
        );

        JsonNode out = JSON.readTree(merged.content());
        assertEquals(25, out.path("concepts").size());
        assertTrue(merged.content().contains("drink per day") && merged.content().contains("days drink in year"));
        assertEquals(40, out.path("termTotals").path("smoking").asInt());
        assertEquals(2, out.path("termTotals").path("alcohol use").asInt());
        assertEquals(42, out.path("total").asInt(), "the dictionary's count of concepts matching any term");
        assertEquals(1, calls.size(), "42 matches fit one page");
    }

    @Test
    void aTermThatMatchedNothingIsReportedAtZeroAndAnotherTermFillsTheSpace() throws Exception {
        String result = page(
            3, "{\"sleep\":0,\"age\":3}", concept("\\\\d\\\\a\\\\", "age"), concept("\\\\d\\\\b\\\\", "age"),
            concept("\\\\d\\\\c\\\\", "age")
        );

        JsonNode out = JSON.readTree(TermBalancedSearch.search("{\"search\":\"sleep | age\"}", pages(newCalls(), result)).content());

        assertEquals(0, out.path("termTotals").path("sleep").asInt());
        assertEquals(3, out.path("concepts").size());
    }

    @Test
    void aPathTwoTermsBothMatchedIsListedOnce() throws Exception {
        String result = page(1, "{\"a\":1,\"b\":1}", concept("\\\\x\\\\", "a", "b"));

        JsonNode out = JSON.readTree(TermBalancedSearch.search("{\"search\":\"a | b\"}", pages(newCalls(), result)).content());

        assertEquals(1, out.path("concepts").size());
        assertEquals(1, out.path("total").asInt());
    }

    @Test
    void searchAndTermsAreBothSentAsOneTermsSearchAtTheLargestPageSize() throws Exception {
        String result = page(2, "{\"sex\":1,\"age\":1}", concept("\\\\d\\\\sex\\\\", "sex"), concept("\\\\d\\\\age\\\\", "age"));
        List<String> fromTerms = newCalls();
        List<String> fromSearch = newCalls();

        JsonNode out = JSON.readTree(TermBalancedSearch.search("{\"terms\":[\"sex\",\"age\"]}", pages(fromTerms, result)).content());
        TermBalancedSearch.search("{\"search\":\"sex | age\"}", pages(fromSearch, result));

        assertEquals(2, out.path("concepts").size());
        for (List<String> calls : List.of(fromTerms, fromSearch)) {
            JsonNode sent = JSON.readTree(calls.getFirst());
            assertEquals(List.of("sex", "age"), List.of(sent.path("terms").get(0).asText(), sent.path("terms").get(1).asText()));
            assertTrue(sent.path("search").isMissingNode(), "search and terms are never both sent: " + sent);
            assertEquals(50, sent.path("pageSize").asInt());
        }
    }

    @Test
    void aResultThatHoldsOnlyTheBestMatchesSaysSoAndOneThatHoldsAllDoesNot() throws Exception {
        String[] firstPage = new String[50];
        for (int i = 0; i < firstPage.length; i++) {
            firstPage[i] = concept("\\\\s\\\\smoking " + i + "\\\\", "smoking");
        }
        String arguments = "{\"search\":\"smoking | alcohol use\",\"pageSize\":10}";

        JsonNode truncated = JSON.readTree(
            TermBalancedSearch.search(arguments, pages(newCalls(), page(5000, "{\"smoking\":4990,\"alcohol use\":10}", firstPage)))
                .content()
        );
        JsonNode whole = JSON.readTree(
            TermBalancedSearch.search(arguments, pages(newCalls(), page(50, "{\"smoking\":40,\"alcohol use\":10}", firstPage))).content()
        );

        assertEquals(TermBalancedSearch.TRUNCATED_NOTE.formatted(300, 5000), truncated.path("note").asText());
        assertTrue(whole.path("note").isMissingNode());
    }

    @Test
    void theRestOfTheMatchesAreFetchedAPageAtATimeSoALaterPageCanSurfaceATerm() throws Exception {
        String[] firstPage = new String[50];
        for (int i = 0; i < firstPage.length; i++) {
            firstPage[i] = concept("\\\\s\\\\smoking " + i + "\\\\", "smoking");
        }
        List<String> calls = newCalls();

        JsonNode out = JSON.readTree(
            TermBalancedSearch.search(
                "{\"search\":\"smoking | alcohol use\",\"pageSize\":10}",
                pages(
                    calls, page(120, "{\"smoking\":118,\"alcohol use\":2}", firstPage), page(120, "{}"),
                    page(
                        120, "{}", concept("\\\\a\\\\drink per day\\\\", "alcohol use"),
                        concept("\\\\a\\\\days drink in year\\\\", "alcohol use")
                    )
                )
            ).content()
        );

        assertEquals(3, calls.size(), "120 matches at 50 a page");
        assertEquals(List.of(0, 1, 2), calls.stream().map(call -> pageNumber(call)).sorted().toList());
        assertTrue(out.path("concepts").toString().contains("drink per day"), out.toString());
        assertEquals(10, out.path("concepts").size());
        assertEquals(120, out.path("total").asInt());
    }

    @Test
    void aSearchWithMoreMatchesThanThePageCapCostsTheFirstPagePlusTheCappedExtraPages() throws Exception {
        List<String> calls = newCalls();
        String first = page(493 * 50, "{\"a\":1,\"b\":1}", concept("\\\\x\\\\", "a"), concept("\\\\y\\\\", "b"));

        assertNotNull(TermBalancedSearch.search("{\"search\":\"a | b\"}", pages(calls, first, first, first, first, first, first, first)));

        assertEquals(1 + TermBalancedSearch.MAX_EXTRA_PAGES, calls.size());
    }

    /** A {@code terms} call for t1, t2, and so on. */
    private static String numberedTerms(int count, int pageSize) {
        return "{\"terms\":[" + IntStream.rangeClosed(1, count).mapToObj(i -> "\"t" + i + "\"").collect(Collectors.joining(","))
            + "],\"pageSize\":" + pageSize + "}";
    }

    /** A dictionary where each term matches {@code perTerm} concepts of its own, and every term matches {@code \\shared\\} if asked. */
    private static Function<String, ToolResult> dictionary(List<String> calls, int perTerm, boolean shared) {
        return arguments -> {
            calls.add(arguments);
            try {
                List<String> terms = new ArrayList<>();
                JSON.readTree(arguments).path("terms").forEach(term -> terms.add(term.asText()));
                List<String> concepts = new ArrayList<>();
                if (shared) {
                    concepts.add(concept("\\\\shared\\\\", terms.toArray(String[]::new)));
                }
                for (String term : terms) {
                    for (int i = 0; i < perTerm; i++) {
                        concepts.add(concept("\\\\" + term + "\\\\" + i + "\\\\", term));
                    }
                }
                int each = perTerm + (shared ? 1 : 0);
                String totals = terms.stream().map(term -> "\"" + term + "\":" + each).collect(Collectors.joining(",", "{", "}"));
                return ToolResult.success(page(concepts.size(), totals, concepts.toArray(String[]::new)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    void aTermsListOverTheToolsLimitIsSearchedInPartsAndAnsweredAsOne() throws Exception {
        List<String> calls = newCalls();

        JsonNode out = JSON.readTree(TermBalancedSearch.search(numberedTerms(11, 25), dictionary(calls, 1, false)).content());

        assertEquals(2, calls.size());
        List<String> sent = new ArrayList<>();
        for (String call : calls) {
            JsonNode terms = JSON.readTree(call).path("terms");
            assertTrue(terms.size() <= TermBalancedSearch.MAX_TERMS, call);
            terms.forEach(term -> sent.add(term.asText()));
        }
        assertEquals(IntStream.rangeClosed(1, 11).mapToObj(i -> "t" + i).toList(), sent);
        assertEquals(11, out.path("termTotals").size());
        assertEquals(11, out.path("concepts").size());
        assertEquals(11, out.path("total").asInt());
    }

    @Test
    void aSearchInPartsShowsAsManyConceptsAsThePartsWouldHaveOnTheirOwn() throws Exception {
        JsonNode out = JSON.readTree(TermBalancedSearch.search(numberedTerms(20, 25), dictionary(newCalls(), 4, false)).content());

        assertEquals(2 * 25, out.path("concepts").size());
        assertEquals(80, out.path("total").asInt());
    }

    @Test
    void aConceptFoundByMoreThanOnePartIsListedAndCountedOnceWithEveryTermThatMatchedIt() throws Exception {
        JsonNode out = JSON.readTree(TermBalancedSearch.search(numberedTerms(12, 25), dictionary(newCalls(), 1, true)).content());

        List<JsonNode> shared = new ArrayList<>();
        out.path("concepts").forEach(concept -> {
            if (concept.path("conceptPath").asText().equals("\\shared\\")) {
                shared.add(concept);
            }
        });
        assertEquals(1, shared.size());
        assertEquals(12, shared.getFirst().path("matchedTerms").size());
        assertEquals(13, out.path("total").asInt());
    }

    @Test
    void aPartThatFailsLeavesTheWholeCallToRunAsItCame() {
        Function<String, ToolResult> works = dictionary(newCalls(), 1, false);

        assertNull(
            TermBalancedSearch.search(
                numberedTerms(11, 25), arguments -> arguments.contains("\"t11\"") ? ToolResult.failure("down") : works.apply(arguments)
            )
        );
    }

    @Test
    void aTermsListTooLongEvenForPartsIsPassedThroughForTheToolToRefuse() {
        Function<String, ToolResult> never = arguments -> {
            throw new AssertionError("should not be called");
        };
        assertNull(TermBalancedSearch.search(numberedTerms(31, 25), never));
        assertNotNull(TermBalancedSearch.search(numberedTerms(30, 25), dictionary(newCalls(), 1, false)));
    }

    @Test
    void aSingleTermALaterPageAFailedPageOrADictionaryWithoutTheBreakdownRunsTheCallAsItCame() {
        Function<String, ToolResult> never = arguments -> {
            throw new AssertionError("should not be called");
        };
        assertNull(TermBalancedSearch.search("{\"search\":\"age\"}", never));
        assertNull(TermBalancedSearch.search("{\"query\":\"a | b\"}", never));
        assertNull(TermBalancedSearch.search("{\"search\":\"a | b\",\"page\":1}", never));
        assertNull(TermBalancedSearch.search("not json", never));
        assertNull(TermBalancedSearch.search("{\"search\":\"a | b\"}", arguments -> ToolResult.failure("down")));
        // A later page that fails leaves the whole call to run as it came.
        String full = page(120, "{\"a\":60,\"b\":60}", concept("\\\\x\\\\", "a"));
        assertNull(
            TermBalancedSearch.search(
                "{\"search\":\"a | b\"}", arguments -> pageNumber(arguments) == 0 ? ToolResult.success(full) : ToolResult.failure("down")
            )
        );
        // No matchedTerms on any concept, as from a dictionary without the term breakdown.
        String bare = "{\"page\":0,\"total\":1,\"concepts\":[{\"conceptPath\":\"\\\\x\\\\\"}],\"termTotals\":{\"a\":1,\"b\":0}}";
        assertNull(TermBalancedSearch.search("{\"search\":\"a | b\"}", arguments -> ToolResult.success(bare)));
    }

    private static int pageNumber(String arguments) {
        try {
            return JSON.readTree(arguments).path("page").asInt();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aTermWhoseMatchesAllRankBelowTheFetchedPagesIsSearchedOnItsOwn() throws Exception {
        List<String> calls = newCalls();
        String[] ageConcepts = new String[50];
        for (int i = 0; i < ageConcepts.length; i++) {
            ageConcepts[i] = concept("\\\\age\\\\" + i + "\\\\", "age");
        }
        String orPage = page(4000, "{\"age\":4000,\"creatinine\":40}", ageConcepts);
        String creatinineOnly = page(40, "{\"creatinine\":40}", concept("\\\\labs\\\\creatinine\\\\", "creatinine"));
        Function<String, ToolResult> search = arguments -> {
            calls.add(arguments);
            try {
                JsonNode call = JSON.readTree(arguments);
                boolean alone = call.path("terms").size() == 1 && "creatinine".equals(call.path("terms").get(0).asText());
                return ToolResult.success(alone ? creatinineOnly : orPage);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        JsonNode out = JSON.readTree(TermBalancedSearch.search("{\"search\":\"age | creatinine\"}", search).content());

        assertTrue(out.path("concepts").toString().contains("creatinine"));
        assertEquals(1 + TermBalancedSearch.MAX_EXTRA_PAGES + 1, calls.size());
    }

    @Test
    void aTermThatIsOnTheFetchedPagesCostsNoExtraCall() throws Exception {
        List<String> calls = newCalls();
        String first = page(2, "{\"a\":1,\"b\":1}", concept("\\\\x\\\\", "a"), concept("\\\\y\\\\", "b"));

        assertNotNull(TermBalancedSearch.search("{\"search\":\"a | b\"}", pages(calls, first)));

        assertEquals(1, calls.size());
    }
}
