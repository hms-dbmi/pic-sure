package edu.harvard.hms.dbmi.avillach.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.config.GatewayRequestInterceptor;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.ConsentClients;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.ConsentClient;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.DictionaryClient;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.FacetFilter;
import io.modelcontextprotocol.common.McpTransportContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Covers the three dictionary tools against a mock gateway: the request each one sends (URL, query parameters, body, replayed caller
 * headers, empty consents), how results are mapped and capped, and how downstream failures become {@link ToolFailure}s that carry no
 * downstream text.
 */
class DictionaryToolsTest {

    private static final String GATEWAY = "http://gateway.test:8080";
    private static final String BEARER = "Bearer caller-token";
    private static final String LEAK = "SECRET-DOWNSTREAM-BODY-7f3a";

    private static final String CONSENTS = "http://psama.test:8090/auth/user/me/consents";

    private MockRestServiceServer server;
    private MockRestServiceServer psamaServer;
    private ConceptSearchTool search;
    private FacetTool facets;
    private ConceptDetailTool detail;
    private DictionaryClient client;
    private McpTransportContext context;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder =
            RestClient.builder().baseUrl(GATEWAY).requestInterceptor(new GatewayRequestInterceptor(GATEWAY, "mcp-token"));
        server = MockRestServiceServer.bindTo(builder).build();
        client = new DictionaryClient(builder.build(), ConsentClients.neverAsked());
        search = new ConceptSearchTool(client);
        facets = new FacetTool(client);
        detail = new ConceptDetailTool(client);
        context = McpTransportContext.create(Map.of(CallerHeaders.KEY, new CallerHeaders(BEARER, null, "req-1", null)));
    }

    @Test
    void searchPostsFilterWithEmptyConsentsAndReplaysTheCaller() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", BEARER)).andExpect(header("X-Request-Id", "req-1"))
            .andExpect(header("X-PIC-SURE-MCP-TOKEN", "mcp-token"))
            .andExpect(content().json("{\"facets\":[],\"search\":\"blood pressure\",\"consents\":[]}", true))
            .andRespond(withSuccess("{\"content\":[],\"totalElements\":0}", MediaType.APPLICATION_JSON));

        ConceptSearchResult result = search.searchConcepts(context, "blood pressure", null, null, null, null);

        server.verify();
        assertThat(result.page()).isZero();
        assertThat(result.total()).isZero();
        assertThat(result.concepts()).isEmpty();
    }

    /** Binds one mock server to both the gateway and PSAMA, and makes the caller one whose search is limited to their studies. */
    private void limitedToTheCallersStudies() {
        RestClient.Builder gateway =
            RestClient.builder().baseUrl(GATEWAY).requestInterceptor(new GatewayRequestInterceptor(GATEWAY, "mcp-token"));
        RestClient.Builder psama = RestClient.builder().baseUrl("http://psama.test:8090");
        server = MockRestServiceServer.bindTo(gateway).build();
        psamaServer = MockRestServiceServer.bindTo(psama).build();
        client = new DictionaryClient(gateway.build(), new ConsentClient(psama.build()));
        search = new ConceptSearchTool(client);
        facets = new FacetTool(client);
        context = McpTransportContext.create(Map.of(CallerHeaders.KEY, new CallerHeaders(BEARER, null, "req-1", null, "user-1", true)));
    }

    @Test
    void everySearchOfALimitedCallerSendsTheirConsentsFromOneLookup() {
        limitedToTheCallersStudies();
        psamaServer.expect(requestTo(CONSENTS)).andExpect(header("Authorization", BEARER))
            .andRespond(withSuccess("{\"consents\":[\"phs000007.c1\"]}", MediaType.APPLICATION_JSON));
        for (
            String path : List.of(
                "/dictionary/concepts?page_number=0&page_size=10", "/dictionary/concepts?page_number=0&page_size=10&term_breakdown=true"
            )
        ) {
            server.expect(requestTo(GATEWAY + path)).andExpect(content().json("{\"consents\":[\"phs000007.c1\"]}"))
                .andRespond(withSuccess("{\"content\":[],\"totalElements\":0}", MediaType.APPLICATION_JSON));
        }
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andExpect(content().json("{\"consents\":[\"phs000007.c1\"]}"))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        search.searchConcepts(context, "blood pressure", null, null, null, null);
        search.searchConcepts(context, null, List.of("sbp", "dbp"), null, null, null);
        facets.listFacets(context, "", null, null);

        server.verify();
        psamaServer.verify();
    }

    @Test
    void aLimitedSearchIsNotSentWhenTheConsentLookupFails() {
        limitedToTheCallersStudies();
        psamaServer.expect(requestTo(CONSENTS)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).body(LEAK));

        assertThatThrownBy(() -> search.searchConcepts(context, "blood pressure", null, null, null, null)).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("which studies the user can access").hasMessageNotContaining(LEAK);

        server.verify();
    }

    @Test
    void searchSendsTheFacetsItWasGiven() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andExpect(
            content()
                .json("{\"facets\":[{\"category\":\"dataset_id\",\"name\":\"Nhanes\"}],\"search\":\"cholesterol\",\"consents\":[]}", true)
        ).andRespond(withSuccess("{\"content\":[],\"totalElements\":6}", MediaType.APPLICATION_JSON));

        ConceptSearchResult result =
            search.searchConcepts(context, "cholesterol", null, null, null, List.of(new FacetFilter("dataset_id", "Nhanes")));

        server.verify();
        assertThat(result.total()).isEqualTo(6);
    }

    @Test
    void aPipeSeparatedSearchWithFacetsIsSentWhole() {
        FacetFilter nhanes = new FacetFilter("dataset_id", "Nhanes");
        String facetBody = "\"facets\":[{\"category\":\"dataset_id\",\"name\":\"Nhanes\"}]";
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andExpect(content().json("{" + facetBody + ",\"search\":\"cholesterol | LDL\"}"))
            .andRespond(withSuccess("{\"content\":[],\"totalElements\":4}", MediaType.APPLICATION_JSON));

        ConceptSearchResult result = search.searchConcepts(context, "cholesterol | LDL", null, null, null, List.of(nhanes));

        server.verify();
        assertThat(result.total()).isEqualTo(4);
    }

    @Test
    void aFacetAloneBrowsesWithAnEmptySearch() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andExpect(
                content().json("{\"facets\":[{\"category\":\"data_type\",\"name\":\"continuous\"}],\"search\":\"\",\"consents\":[]}", true)
            ).andRespond(withSuccess("{\"content\":[],\"totalElements\":863}", MediaType.APPLICATION_JSON));
        List<FacetFilter> continuous = List.of(new FacetFilter("data_type", "continuous"));

        assertThat(search.searchConcepts(context, "", null, null, null, continuous).total()).isEqualTo(863);
        server.verify();
    }

    @Test
    void aMissingQueryWithFacetsBrowsesToo() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andExpect(content().json("{\"search\":\"\"}", false))
            .andRespond(withSuccess("{\"content\":[],\"totalElements\":1}", MediaType.APPLICATION_JSON));

        search.searchConcepts(context, null, null, null, null, List.of(new FacetFilter("data_type", "continuous")));

        server.verify();
    }

    @Test
    void aBlankQueryStillNeedsFacetsToBeAccepted() {
        assertThatThrownBy(() -> search.searchConcepts(context, "", null, null, null, List.of())).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("search");
        assertThatThrownBy(() -> search.searchConcepts(context, " ", null, null, null, null)).isInstanceOf(ToolFailure.class);
        server.verify();
    }

    @Test
    void searchWithEmptyOrNoFacetsSendsNone() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andExpect(content().json("{\"facets\":[],\"search\":\"x\"}", false))
            .andRespond(withSuccess("{\"content\":[],\"totalElements\":0}", MediaType.APPLICATION_JSON));

        search.searchConcepts(context, "x", null, null, null, List.of());

        server.verify();
    }

    @Test
    void searchRefusesAMalformedFacetListBeforeCallingTheDictionary() {
        List<FacetFilter> tooMany =
            IntStream.range(0, ConceptSearchTool.MAX_FACETS + 1).mapToObj(i -> new FacetFilter("c", "n" + i)).toList();
        List<FacetFilter> withNull = java.util.Arrays.asList(new FacetFilter("c", "n"), null);

        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, tooMany)).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("facets");
        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, withNull)).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, List.of(new FacetFilter(null, "n"))))
            .isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, List.of(new FacetFilter("c", " "))))
            .isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, List.of(new FacetFilter("c", "a\nb"))))
            .isInstanceOf(ToolFailure.class);
        assertThatThrownBy(
            () -> search.searchConcepts(
                context, "x", null, null, null, List.of(new FacetFilter("c", "n".repeat(ConceptSearchTool.MAX_FACET_TEXT_LENGTH + 1)))
            )
        ).isInstanceOf(ToolFailure.class);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"0,0,1", "2,7,7", "-4,100,50", "1,0,1"})
    void searchBoundsPagingArguments(int page, int pageSize, int expectedSize) {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=" + Math.max(page, 0) + "&page_size=" + expectedSize))
            .andRespond(withSuccess("{\"content\":[],\"totalElements\":0}", MediaType.APPLICATION_JSON));

        search.searchConcepts(context, "sex", null, page, pageSize, null);

        server.verify();
    }

    @Test
    void searchMapsAContinuousAndACategoricalConcept() {
        String values25 = IntStream.range(0, 25).mapToObj(i -> "\"v" + i + "\"").collect(Collectors.joining(","));
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andRespond(withSuccess("""
            {"content":[
              {"type":"Continuous","conceptPath":"\\\\phs1\\\\age\\\\","name":"age","display":"Age","dataset":"phs1",
               "description":"Age in years","allowFiltering":true,"min":18.0,"max":90.5,"studyAcronym":"FHS",
               "meta":{"secret":"x"},"children":[{"conceptPath":"c"}],"table":{"a":1},"study":{"b":2},"unknownField":true},
              {"type":"Categorical","conceptPath":"\\\\phs1\\\\sex\\\\","name":"sex","display":"Sex","dataset":"phs1",
               "description":"","values":[%s],"studyAcronym":"FHS","meta":{"secret":"y"}}
            ],"pageable":{"pageNumber":0},"totalElements":38,"totalPages":4}""".formatted(values25), MediaType.APPLICATION_JSON));

        ConceptSearchResult result = search.searchConcepts(context, "x", null, 0, 10, null);

        assertThat(result.total()).isEqualTo(38);
        ConceptSummary age = result.concepts().get(0);
        assertThat(age.type()).isEqualTo("continuous");
        assertThat(age.conceptPath()).isEqualTo("\\phs1\\age\\");
        assertThat(age.min()).isEqualTo(18.0);
        assertThat(age.max()).isEqualTo(90.5);
        assertThat(age.values()).isNull();
        assertThat(age.valuesOmitted()).isNull();
        assertThat(age.meta()).isNull();
        assertThat(age.name()).isNull();
        ConceptSummary sex = result.concepts().get(1);
        assertThat(sex.type()).isEqualTo("categorical");
        assertThat(sex.values()).hasSize(20).startsWith("v0").endsWith("v19");
        assertThat(sex.valuesOmitted()).isEqualTo(5);
        assertThat(sex.min()).isNull();
        assertThat(sex.meta()).isNull();
    }

    @Test
    void searchLeavesOutADisplayNameAndDatasetThePathAlreadyGives() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andRespond(withSuccess("""
            {"content":[
              {"type":"Categorical","conceptPath":"\\\\Nhanes\\\\demographics\\\\SEX\\\\","display":"SEX","dataset":"Nhanes"},
              {"type":"Categorical","conceptPath":"\\\\phs1\\\\pht2\\\\phv3\\\\","display":"Sex","dataset":"phs000001"}
            ],"totalElements":2}""", MediaType.APPLICATION_JSON));

        List<ConceptSummary> concepts = search.searchConcepts(context, "sex", null, null, null, null).concepts();

        assertThat(concepts.get(0).display()).isNull();
        assertThat(concepts.get(0).dataset()).isNull();
        assertThat(concepts.get(1).display()).isEqualTo("Sex");
        assertThat(concepts.get(1).dataset()).isEqualTo("phs000001");
    }

    @Test
    void searchReadsTheTotalFromTheNestedPageForm() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andRespond(withSuccess("{\"content\":[],\"page\":{\"size\":10,\"totalElements\":41}}", MediaType.APPLICATION_JSON));

        assertThat(search.searchConcepts(context, "x", null, null, null, null).total()).isEqualTo(41);
    }

    @Test
    void categoricalWithExactlyTheCapReportsNoOmission() {
        String values20 = IntStream.range(0, 20).mapToObj(i -> "\"v" + i + "\"").collect(Collectors.joining(","));
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andRespond(
            withSuccess(
                "{\"content\":[{\"type\":\"Categorical\",\"conceptPath\":\"p\",\"values\":[" + values20 + "]}],\"totalElements\":1}",
                MediaType.APPLICATION_JSON
            )
        );

        ConceptSummary concept = search.searchConcepts(context, "x", null, null, null, null).concepts().get(0);

        assertThat(concept.values()).hasSize(20);
        assertThat(concept.valuesOmitted()).isNull();
    }

    @Test
    void searchRejectsBadQueriesWithoutCallingTheGateway() {
        assertThatThrownBy(() -> search.searchConcepts(context, null, null, null, null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage("Give 'search', 'terms', or 'facets'.");
        assertThatThrownBy(() -> search.searchConcepts(context, "   ", null, null, null, null)).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> search.searchConcepts(context, "x".repeat(501), null, null, null, null)).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> search.searchConcepts(context, "a\nb", null, null, null, null)).isInstanceOf(ToolFailure.class);
        server.verify();
    }

    @Test
    void facetsPostsTheSameFilterShapeWithEmptyConsents() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", BEARER)).andExpect(header("X-PIC-SURE-MCP-TOKEN", "mcp-token"))
            .andExpect(content().json("{\"facets\":[],\"search\":\"asthma\",\"consents\":[]}", true)).andRespond(
                withSuccess(
                    "[{\"name\":\"study_ids\",\"display\":\"Study\",\"description\":\"d\",\"facets\":"
                        + "[{\"name\":\"phs1\",\"display\":\"FHS\",\"count\":12,\"children\":[],\"meta\":{}}]}]",
                    MediaType.APPLICATION_JSON
                )
            );

        FacetResult result = facets.listFacets(context, "asthma", null, null);

        server.verify();
        assertThat(result.search()).isEqualTo("asthma");
        assertThat(result.categoriesOmitted()).isNull();
        assertThat(result.categories()).singleElement().satisfies(category -> {
            assertThat(category.name()).isEqualTo("study_ids");
            assertThat(category.facetsOmitted()).isNull();
            assertThat(category.facets()).singleElement().satisfies(f -> {
                assertThat(f.name()).isEqualTo("phs1");
                assertThat(f.count()).isEqualTo(12);
            });
        });
    }

    @Test
    void facetsWithNoSearchSendsAnEmptySearchString() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets"))
            .andExpect(content().json("{\"facets\":[],\"search\":\"\",\"consents\":[]}", true))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        FacetResult result = facets.listFacets(context, null, null, null);

        server.verify();
        assertThat(result.categories()).isEmpty();
    }

    @Test
    void facetsCapCategoriesAndFacetsPerCategory() {
        String facetJson =
            IntStream.range(0, 30).mapToObj(i -> "{\"name\":\"f" + i + "\",\"count\":" + i + "}").collect(Collectors.joining(","));
        String categoriesJson = IntStream.range(0, 27).mapToObj(i -> "{\"name\":\"c" + i + "\",\"facets\":[" + facetJson + "]}")
            .collect(Collectors.joining(","));
        server.expect(requestTo(GATEWAY + "/dictionary/facets"))
            .andRespond(withSuccess("[" + categoriesJson + "]", MediaType.APPLICATION_JSON));

        FacetResult result = facets.listFacets(context, "", null, null);

        assertThat(result.categories()).hasSize(FacetTool.MAX_CATEGORIES);
        assertThat(result.categoriesOmitted()).isEqualTo(2);
        assertThat(result.categories().get(0).facets()).hasSize(FacetTool.MAX_FACETS_PER_CATEGORY);
        assertThat(result.categories().get(0).facetsOmitted()).isEqualTo(5);
    }

    @Test
    void facetsListNestedFacetsAfterTheirParent() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess(
                "[{\"name\":\"dataset_id\",\"facets\":[{\"name\":\"phs1\",\"count\":5,\"children\":"
                    + "[{\"name\":\"phs1.v2\",\"display\":\"FHS v2\",\"count\":3}]},{\"name\":\"phs2\",\"count\":1}]}]",
                MediaType.APPLICATION_JSON
            )
        );

        FacetResult result = facets.listFacets(context, "", null, null);

        assertThat(result.categories().get(0).facets()).containsExactly(
            new FacetResult.Facet("phs1", null, 5, null), new FacetResult.Facet("phs1.v2", "FHS v2", 3, "phs1"),
            new FacetResult.Facet("phs2", null, 1, null)
        );
    }

    @Test
    void categoryAndMatchFindAFacetTheCapWouldDrop() {
        String facetJson = IntStream.range(0, 40).mapToObj(i -> "{\"name\":\"f" + i + "\",\"display\":\"Facet " + i + "\",\"count\":1}")
            .collect(Collectors.joining(","));
        // The other category holds a facet that matches too, so only the category filter can leave it out.
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess(
                "[{\"name\":\"other\",\"facets\":[{\"name\":\"f37\",\"display\":\"Facet 37\"}]},{\"name\":\"c\",\"facets\":[" + facetJson
                    + "]}]",
                MediaType.APPLICATION_JSON
            )
        );

        FacetResult result = facets.listFacets(context, "", "c", "FACET 37");

        assertThat(result.categories()).singleElement().satisfies(category -> {
            assertThat(category.name()).isEqualTo("c");
            assertThat(category.facets()).extracting(FacetResult.Facet::name).containsExactly("f37");
            assertThat(category.facetsOmitted()).isNull();
        });
    }

    @Test
    void categoryAloneListsOnlyThatCategoryWithTheCapStillApplied() {
        String facetJson = IntStream.range(0, 30).mapToObj(i -> "{\"name\":\"f" + i + "\",\"count\":1}").collect(Collectors.joining(","));
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess(
                "[{\"name\":\"a\",\"facets\":[{\"name\":\"x\"}]},{\"name\":\"c\",\"facets\":[" + facetJson + "]}]",
                MediaType.APPLICATION_JSON
            )
        );

        FacetResult result = facets.listFacets(context, "", "c", null);

        assertThat(result.categoriesOmitted()).isNull();
        assertThat(result.categories()).singleElement().satisfies(category -> {
            assertThat(category.name()).isEqualTo("c");
            assertThat(category.facets()).hasSize(FacetTool.MAX_FACETS_PER_CATEGORY);
            assertThat(category.facetsOmitted()).isEqualTo(5);
        });
    }

    @Test
    void anUnknownCategoryListsNothing() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets"))
            .andRespond(withSuccess("[{\"name\":\"a\",\"facets\":[{\"name\":\"x\"}]}]", MediaType.APPLICATION_JSON));

        FacetResult result = facets.listFacets(context, "", "nope", null);

        assertThat(result.categories()).isEmpty();
        assertThat(result.categoriesOmitted()).isNull();
    }

    @Test
    void matchReadsTheFacetNameIgnoringCase() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess("[{\"name\":\"a\",\"facets\":[{\"name\":\"bmi_2020\"},{\"name\":\"age\"}]}]", MediaType.APPLICATION_JSON)
        );

        FacetResult result = facets.listFacets(context, "", null, "  BMI ");

        assertThat(result.categories().get(0).facets()).extracting(FacetResult.Facet::name).containsExactly("bmi_2020");
    }

    @Test
    void aNestedFacetNamesItsImmediateParentAndMatchesOnItsOwn() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess(
                "[{\"name\":\"dataset_id\",\"facets\":[{\"name\":\"phs1\",\"children\":[{\"name\":\"phs1.v2\",\"children\":"
                    + "[{\"name\":\"phs1.v2.p1\",\"display\":\"Consent 1\"}]}]}]}]",
                MediaType.APPLICATION_JSON
            )
        );

        FacetResult result = facets.listFacets(context, "", null, "consent");

        assertThat(result.categories().get(0).facets()).containsExactly(new FacetResult.Facet("phs1.v2.p1", "Consent 1", null, "phs1.v2"));
    }

    @Test
    void facetsRejectBadCategoryOrMatchWithoutCallingTheGateway() {
        String tooLong = "x".repeat(FacetTool.MAX_FILTER_LENGTH + 1);

        assertThatThrownBy(() -> facets.listFacets(context, "", tooLong, null)).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("category");
        assertThatThrownBy(() -> facets.listFacets(context, "", null, tooLong)).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("match");
        assertThatThrownBy(() -> facets.listFacets(context, "", "a\nb", null)).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> facets.listFacets(context, "", null, "a\u0000b")).isInstanceOf(ToolFailure.class);
        server.verify();
    }

    @Test
    void matchDropsCategoriesWithNoMatchingFacet() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(
            withSuccess(
                "[{\"name\":\"a\",\"facets\":[{\"name\":\"asthma\"}]},{\"name\":\"b\",\"facets\":[{\"name\":\"bmi\"}]}]",
                MediaType.APPLICATION_JSON
            )
        );

        FacetResult result = facets.listFacets(context, "", null, "bm");

        assertThat(result.categories()).extracting(FacetResult.Category::name).containsExactly("b");
    }

    @Test
    void detailPostsTheRawConceptPathToTheDatasetUrl() {
        String path = "\\phs1\\pht1\\phv1\\age\\";
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/phs1")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", BEARER)).andExpect(header("X-PIC-SURE-MCP-TOKEN", "mcp-token"))
            .andExpect(content().string(path)).andRespond(
                withSuccess(
                    "{\"type\":\"Continuous\",\"conceptPath\":\"p\",\"name\":\"age\",\"display\":\"Age\",\"dataset\":\"phs1\","
                        + "\"min\":1.0,\"max\":2.0,\"children\":[{\"conceptPath\":\"c\"}],\"meta\":{\"unit\":\"years\",\"long\":\""
                        + "y".repeat(400) + "\"}}",
                    MediaType.APPLICATION_JSON
                )
            );

        ConceptSummary result = detail.getConcept(context, "phs1", path);

        server.verify();
        assertThat(result.name()).isEqualTo("age");
        assertThat(result.type()).isEqualTo("continuous");
        assertThat(result.meta()).containsEntry("unit", "years");
        assertThat(result.meta().get("long")).hasSize(ConceptSummary.MAX_META_VALUE_LENGTH);
    }

    @Test
    void detailEncodesADatasetThatHoldsASlash() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/a%2Fb"))
            .andRespond(withSuccess("{\"type\":\"Categorical\",\"conceptPath\":\"p\"}", MediaType.APPLICATION_JSON));

        detail.getConcept(context, "a/b", "\\p\\");

        server.verify();
    }

    @Test
    void detailClientEncodesATraversalDatasetInsideTheDetailPath() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/..%2F..%2Fhpds%2Fauth")).andExpect(request -> {
            assertThat(request.getURI().getRawPath()).startsWith("/dictionary/concepts/detail/").doesNotContain("/hpds/");
            assertThat(request.getURI().normalize().getRawPath()).startsWith("/dictionary/concepts/detail/");
        }).andRespond(withSuccess("{\"type\":\"Categorical\",\"conceptPath\":\"p\"}", MediaType.APPLICATION_JSON));

        client.conceptDetail("../../hpds/auth", "\\p\\", new CallerHeaders(BEARER, null, "req-1", null));

        server.verify();
    }

    @Test
    void detailRejectsBadArgumentsWithoutCallingTheGateway() {
        assertThatThrownBy(() -> detail.getConcept(context, null, "\\p\\")).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> detail.getConcept(context, "phs1", null)).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> detail.getConcept(context, "..", "\\p\\")).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> detail.getConcept(context, "phs1", "x".repeat(2001))).isInstanceOf(ToolFailure.class);
        server.verify();
    }

    @Test
    void detailNotFoundPointsTheModelToSearch() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/phs1")).andRespond(withStatus(HttpStatus.NOT_FOUND).body(LEAK));

        assertThatThrownBy(() -> detail.getConcept(context, "phs1", "\\p\\")).isInstanceOf(ToolFailure.class)
            .hasMessage("Concept path not found. Call search_concepts to find valid paths.").hasNoCause();
    }

    @ParameterizedTest
    @CsvSource(
        {"401,The caller is not authorized for the dictionary.", "403,The caller is not authorized for the dictionary.",
            "500,The dictionary is unavailable. Try again shortly.", "503,The dictionary is unavailable. Try again shortly.",
            "400,The dictionary rejected the request."}
    )
    void everyToolMapsDownstreamStatusesToShortMessagesWithoutTheBody(int status, String expected) {
        HttpStatus httpStatus = HttpStatus.valueOf(status);
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andRespond(withStatus(httpStatus).body(LEAK).contentType(MediaType.TEXT_PLAIN));
        server.expect(requestTo(GATEWAY + "/dictionary/facets"))
            .andRespond(withStatus(httpStatus).body(LEAK).contentType(MediaType.TEXT_PLAIN));
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/phs1"))
            .andRespond(withStatus(httpStatus).body(LEAK).contentType(MediaType.TEXT_PLAIN));

        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage(expected).hasNoCause().satisfies(e -> assertThat(e.getMessage()).doesNotContain(LEAK));
        assertThatThrownBy(() -> facets.listFacets(context, "x", null, null)).isInstanceOf(ToolFailure.class).hasMessage(expected)
            .hasNoCause();
        assertThatThrownBy(() -> detail.getConcept(context, "phs1", "\\p\\")).isInstanceOf(ToolFailure.class).hasMessage(expected)
            .hasNoCause();
    }

    @Test
    void searchAndFacetsNotFoundIsNeutralAndDoesNotPointBackAtSearch() {
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10"))
            .andRespond(withStatus(HttpStatus.NOT_FOUND).body(LEAK));
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(withStatus(HttpStatus.NOT_FOUND).body(LEAK));

        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage("The dictionary endpoint was not found.").hasNoCause();
        assertThatThrownBy(() -> facets.listFacets(context, "x", null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage("The dictionary endpoint was not found.").hasNoCause();
    }

    @Test
    void connectionFailureBecomesUnavailableWithoutTheHostOrCause() {
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(withException(new IOException("refused gateway.test:8080")));

        assertThatThrownBy(() -> facets.listFacets(context, "x", null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage("The dictionary is unavailable. Try again shortly.").hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 204, 302})
    void everyToolTreatsAResponseWithNoBodyAsUnavailable(int status) {
        String unavailable = "The dictionary is unavailable. Try again shortly.";
        server.expect(requestTo(GATEWAY + "/dictionary/concepts?page_number=0&page_size=10")).andRespond(noBody(status));
        server.expect(requestTo(GATEWAY + "/dictionary/facets")).andRespond(noBody(status));
        server.expect(requestTo(GATEWAY + "/dictionary/concepts/detail/phs1")).andRespond(noBody(status));

        assertThatThrownBy(() -> search.searchConcepts(context, "x", null, null, null, null)).isInstanceOf(ToolFailure.class)
            .hasMessage(unavailable).hasNoCause();
        assertThatThrownBy(() -> facets.listFacets(context, "x", null, null)).isInstanceOf(ToolFailure.class).hasMessage(unavailable)
            .hasNoCause();
        assertThatThrownBy(() -> detail.getConcept(context, "phs1", "\\p\\")).isInstanceOf(ToolFailure.class).hasMessage(unavailable)
            .hasNoCause();
        server.verify();
    }

    static ResponseCreator noBody(int status) {
        return withStatus(HttpStatus.valueOf(status)).header("Location", "http://elsewhere.test/");
    }
}
