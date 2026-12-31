package edu.harvard.hms.dbmi.avillach.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.config.GatewayRequestInterceptor;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.GeneClient;
import io.modelcontextprotocol.common.McpTransportContext;

/**
 * Covers {@code search_genes} against a mock gateway: the lookup it sends as the caller, how a name is told from names that only contain
 * it, the argument rules that hold before any request is sent, and how a downstream failure becomes a {@link ToolFailure} without its body.
 */
class GeneSearchToolTest {

    private static final String GATEWAY = "http://gateway.test:8080";
    private static final String BEARER = "Bearer caller-token";
    private static final String LEAK = "SECRET-DOWNSTREAM-BODY-2d7c";

    private MockRestServiceServer server;
    private GeneSearchTool tool;
    private McpTransportContext context;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder =
            RestClient.builder().baseUrl(GATEWAY).requestInterceptor(new GatewayRequestInterceptor(GATEWAY, "mcp-token"));
        server = MockRestServiceServer.bindTo(builder).build();
        tool = new GeneSearchTool(new GeneClient(builder.build()));
        context = McpTransportContext.create(Map.of(CallerHeaders.KEY, new CallerHeaders(BEARER, null, "req-3", null)));
    }

    private static String url(String text) {
        return GATEWAY + "/hpds/auth/search/values?genomicConceptPath=Gene_with_variant&query=" + text + "&page=1&size="
            + GeneClient.PAGE_SIZE;
    }

    private void answers(String text, String... genes) {
        String results = List.of(genes).stream().map(gene -> "\"" + gene + "\"").collect(Collectors.joining(","));
        server.expect(requestTo(url(text))).andRespond(
            withSuccess("{\"results\":[" + results + "],\"page\":1,\"total\":" + genes.length + "}", MediaType.APPLICATION_JSON)
        );
    }

    @Test
    void looksUpEachNameAsTheCaller() {
        server.expect(requestTo(url("FTO"))).andExpect(method(HttpMethod.GET)).andExpect(header("Authorization", BEARER))
            .andExpect(header("X-PIC-SURE-MCP-TOKEN", "mcp-token"))
            .andRespond(withSuccess("{\"results\":[\"FTO\"],\"page\":1,\"total\":1}", MediaType.APPLICATION_JSON));
        answers("MC4R", "MC4R");

        GeneSearchResult result = tool.searchGenes(context, List.of("FTO", "MC4R"));

        assertThat(result.genes()).extracting(GeneSearchResult.Match::gene).containsExactly("FTO", "MC4R");
        server.verify();
    }

    @Test
    void anExactNameIsFoundWhateverItsCase() {
        answers("bdnf", "BDNF", "BDNF-AS");

        GeneSearchResult.Match match = tool.searchGenes(context, List.of("bdnf")).genes().getFirst();

        assertThat(match.search()).isEqualTo("bdnf");
        assertThat(match.gene()).isEqualTo("BDNF");
        assertThat(match.similar()).containsExactly("BDNF-AS");
    }

    @Test
    void aNameTheDataDoesNotHoldHasNoGeneButListsSimilarOnes() {
        answers("ORMDL", "ORMDL3", "ORMDL1");

        GeneSearchResult.Match match = tool.searchGenes(context, List.of("ORMDL")).genes().getFirst();

        assertThat(match.gene()).isNull();
        assertThat(match.similar()).containsExactly("ORMDL1", "ORMDL3");
    }

    @Test
    void similarNamesAreCutAndTheRestCounted() {
        answers("ZNF", IntStream.range(100, 130).mapToObj(i -> "ZNF" + i).toArray(String[]::new));

        GeneSearchResult.Match match = tool.searchGenes(context, List.of("ZNF")).genes().getFirst();

        assertThat(match.similar()).hasSize(GeneSearchTool.MAX_SIMILAR);
        assertThat(match.similarOmitted()).isEqualTo(30 - GeneSearchTool.MAX_SIMILAR);
    }

    @Test
    void aRepeatedNameIsLookedUpOnce() {
        answers("FTO", "FTO");

        assertThat(tool.searchGenes(context, List.of("FTO", " FTO ")).genes()).hasSize(1);
        server.verify();
    }

    @Test
    void badArgumentsAreRefusedBeforeAnyRequest() {
        assertThatThrownBy(() -> tool.searchGenes(context, null)).isInstanceOf(ToolFailure.class).hasMessageContaining("names");
        assertThatThrownBy(() -> tool.searchGenes(context, List.of())).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> tool.searchGenes(context, List.of(" "))).isInstanceOf(ToolFailure.class);
        assertThatThrownBy(() -> tool.searchGenes(context, Collections.nCopies(GeneSearchTool.MAX_NAMES + 1, "FTO")))
            .isInstanceOf(ToolFailure.class).hasMessageContaining(String.valueOf(GeneSearchTool.MAX_NAMES));
        server.verify();
    }

    @Test
    void aCallerWithNoTokenIsRefusedBeforeAnyRequest() {
        McpTransportContext anonymous = McpTransportContext.create(Map.of(CallerHeaders.KEY, new CallerHeaders(null, null, "req-3", null)));

        assertThatThrownBy(() -> tool.searchGenes(anonymous, List.of("FTO"))).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("Sign in");
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"401,sign in", "403,access", "502,genomic data", "500,unavailable"})
    void aFailedLookupSaysWhatWentWrongWithoutTheDownstreamBody(int status, String expected) {
        server.expect(requestTo(url("FTO"))).andRespond(withStatus(HttpStatus.valueOf(status)).body(LEAK));

        assertThatThrownBy(() -> tool.searchGenes(context, List.of("FTO"))).isInstanceOf(ToolFailure.class).hasMessageContaining(expected)
            .hasMessageNotContaining(LEAK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"total\":0}"})
    void anAnswerWithoutResultsIsAFailedLookupNotAMissingGene(String body) {
        server.expect(requestTo(url("FTO"))).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> tool.searchGenes(context, List.of("FTO"))).isInstanceOf(ToolFailure.class)
            .hasMessageContaining("unavailable");
    }
}
