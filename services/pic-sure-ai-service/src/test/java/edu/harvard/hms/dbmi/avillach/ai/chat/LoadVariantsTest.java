package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.audit.AuditCapture;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.VariantLoader;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.DataSchema;
import edu.harvard.hms.dbmi.avillach.ai.workbench.LoadedFile;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.GenomicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilterType;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code load_variants}: the gene check, the count and excerpt queries as the researcher, the limits, and what the model is told. */
class LoadVariantsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CALLER = new CallerContext("Bearer researcher-jwt", "req-1", "user-1", "authorized");
    private static final String SYNC = "/hpds/auth/query/sync";
    private static final String SEX = "\\phs1\\demo\\sex\\";
    private static final String VCF = "CHROM\tPOSITION\tREF\tALT\tGene_with_variant\tPatients with this variant in subset"
        + "\tPatients with this variant NOT in subset\t990001\t990002\n16\t53767042\tT\tC\tFTO\t1/2\t0/0\t0/1\t0/0\n"
        + "18\t60217517\tG\tA\tMC4R\t2/2\t0/0\t0/1\t1/1\n";

    private final AuditCapture capture = new AuditCapture();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);
    private final MemoryWorkbench workbench = new MemoryWorkbench();
    private WireMockServer server;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private WorkbenchTools tools(long maxVariants, long maxRows, int maxLoads) {
        VariantLoader loader = new VariantLoader(
            server.baseUrl(), Duration.ofSeconds(2), new VariantLoader.Limits(maxVariants, maxRows, 1_000_000, Duration.ofMillis(800)),
            capture.audit
        );
        return new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, null, maxLoads, logs, loader);
    }

    private ToolResult load(String arguments, TurnState state) {
        return tools(100, 1000, 2).call("load_variants", args(arguments), CALLER, state);
    }

    private void stub(String resultType, ResponseDefinitionBuilder response) {
        server.stubFor(
            post(urlEqualTo(SYNC)).withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo(resultType))).willReturn(response)
        );
    }

    private void stubCount(String count) {
        stub("VARIANT_COUNT_FOR_QUERY", aResponse().withHeader("Content-Type", "application/json").withBody("{\"count\":" + count + "}"));
    }

    private void stubExcerpt(String body) {
        // The query service labels every synchronous answer JSON, whatever it holds.
        stub("VCF_EXCERPT", aResponse().withHeader("Content-Type", "application/json").withBody(body));
    }

    private static TurnState turn(GenomicFilter... genomic) {
        ProposeQueryInput query = new ProposeQueryInput(
            List.of("\\phs1\\demo\\age\\"),
            new ProposeQueryInput.Filter(PhenotypicFilterType.FILTER, SEX, Set.of("Female"), null, null, null), List.of(genomic)
        );
        TurnState state = new TurnState(query);
        state.owner = CALLER.owner();
        state.conversationId = "conv-1";
        state.workbenchOffered = true;
        state.learnPathsFrom(
            "search_genes",
            "{\"genes\":[{\"search\":\"FTO\",\"gene\":\"FTO\",\"similar\":[],\"similarOmitted\":0},"
                + "{\"search\":\"mc4\",\"gene\":null,\"similar\":[\"MC4R\"],\"similarOmitted\":0}]}"
        );
        return state;
    }

    private static JsonNode args(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private int requests() {
        return server.getAllServeEvents().size();
    }

    @Test
    void isOfferedOnlyWhenALoaderIsConfigured() {
        assertTrue(tools(1, 1, 1).definitions().stream().anyMatch(d -> d.name().equals("load_variants")));
        assertFalse(
            new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3).definitions().stream()
                .anyMatch(d -> d.name().equals("load_variants"))
        );
    }

    @Test
    void oneExcerptQueryNamesEveryGeneWithTheResearchersFiltersAndToken() {
        stubCount("2");
        stubExcerpt(VCF);

        ToolResult result = load("{\"genes\":[\"FTO\",\"mc4r\"],\"severity\":[\"HIGH\"],\"frequency\":[\"Rare\",\"Novel\"]}", turn());

        assertFalse(result.error(), result.content());
        assertEquals(2, requests());
        var excerpts = server.findAll(
            postRequestedFor(urlEqualTo(SYNC)).withHeader("Authorization", equalTo("Bearer researcher-jwt"))
                .withRequestBody(matchingJsonPath("$.query.expectedResultType", equalTo("VCF_EXCERPT")))
        );
        assertEquals(1, excerpts.size());
        JsonNode query = args(excerpts.getFirst().getBodyAsString()).path("query");
        assertEquals(SEX, query.path("phenotypicClause").path("conceptPath").asText());
        assertEquals("[\"FTO\",\"MC4R\"]", query.path("genomicFilters").path(0).path("values").toString());
        assertEquals("Variant_severity", query.path("genomicFilters").path(1).path("key").asText());
        assertEquals("Variant_frequency_as_text", query.path("genomicFilters").path(2).path("key").asText());
        assertEquals(3, query.path("genomicFilters").size());
    }

    @Test
    void theFileHasOneRowPerPatientPerVariantAndTheTurnReportsIt() {
        stubCount("2");
        stubExcerpt(VCF);
        TurnState state = turn();

        load("{\"genes\":[\"FTO\",\"MC4R\"]}", state);

        String file = workbench.files.keySet().iterator().next();
        assertTrue(file.matches("variants-[0-9a-f]{8}\\.csv"), file);
        assertEquals("""
            Patient ID,CHROM,POSITION,REF,ALT,Gene_with_variant,genotype
            990001,16,53767042,T,C,FTO,0/1
            990001,18,60217517,G,A,MC4R,0/1
            990002,18,60217517,G,A,MC4R,1/1
            """, workbench.files.get(file));
        assertEquals(List.of(new CohortLoad(3, 7)), state.cohortLoads);
        assertEquals(List.of(file), logs.forKey(new ConversationStore.Key(CALLER.owner(), "conv-1")).files());
    }

    @Test
    void theModelSeesCountsColumnNamesAndTheFileNameButNoPatientId() {
        stubCount("2");
        stubExcerpt(VCF);

        ToolResult result = load("{\"genes\":[\"FTO\",\"MC4R\"]}", turn());

        JsonNode content = args(result.content()).path("untrusted_sandbox_output");
        assertEquals(3, content.path("rows").asInt());
        assertEquals(7, content.path("columns").asInt());
        assertEquals("Patient ID", content.path("column_names").path(0).asText());
        assertTrue(content.path("path").asText().startsWith("variants-"));
        assertEquals(4, content.size());
        assertFalse(result.content().contains("99000"), result.content());
        assertFalse(capture.json().contains("99000"), capture.json());
    }

    @Test
    void aGeneNoSearchReturnedIsRefusedBeforeAnyQuery() {
        ToolResult result = load("{\"genes\":[\"FTO\",\"MADEUP1\"]}", turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("MADEUP1") && result.content().contains("search_genes"), result.content());
        assertEquals(0, requests());
    }

    @Test
    void badArgumentsAreRefusedBeforeAnyQuery() {
        for (
            String bad : List.of(
                "[]", "{}", "{\"genes\":[]}", "{\"genes\":\"FTO\"}", "{\"genes\":[1]}", "{\"genes\":[\"FTO\"],\"severity\":[\"BAD\"]}",
                "{\"genes\":[\"FTO\"],\"frequency\":\"Rare\"}"
            )
        ) {
            assertTrue(load(bad, turn()).error(), bad);
        }
        assertEquals(0, requests());
    }

    @Test
    void moreVariantsThanTheLimitLoadsNothingAndGivesBothNumbers() {
        stubCount("101");

        ToolResult result = load("{\"genes\":[\"FTO\"]}", turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("101") && result.content().contains("limit of 100"), result.content());
        assertEquals(1, requests());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void aCountAtTheLimitIsLoaded() {
        stubCount("100");
        stubExcerpt(VCF);

        assertFalse(load("{\"genes\":[\"FTO\"]}", turn()).error());
    }

    @Test
    void noVariantsIsAnAnswerAndNeverAFile() {
        stubCount("0");
        assertTrue(load("{\"genes\":[\"FTO\"]}", turn()).content().contains("No variants"));
        assertEquals(1, requests());

        stubCount("3");
        stubExcerpt("No Variants Found\n");
        ToolResult result = load("{\"genes\":[\"FTO\"]}", turn());

        assertFalse(result.error());
        assertTrue(result.content().contains("No variants"), result.content());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void anExcerptSwitchedOffInHpdsSaysSoAndLoadsNothing() {
        stubCount("2");
        stubExcerpt("VCF_EXCERPT query type not allowed");

        ToolResult result = load("{\"genes\":[\"FTO\"]}", turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("not available"), result.content());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void aConsentDenialSaysTheResearcherHasNoGenomicAccess() {
        stub(
            "VARIANT_COUNT_FOR_QUERY",
            aResponse().withStatus(403).withHeader("Content-Type", "application/json").withBody("{\"errorType\":\"consent_denied\"}")
        );
        assertTrue(load("{\"genes\":[\"FTO\"]}", turn()).content().contains("access to genomic data"));

        stub("VARIANT_COUNT_FOR_QUERY", aResponse().withStatus(403));
        ToolResult other = load("{\"genes\":[\"FTO\"]}", turn());
        assertTrue(other.content().startsWith("Access denied"), other.content());
        assertFalse(other.content().contains("genomic data"), other.content());
    }

    @Test
    void aFailedOrSlowQueryLoadsNothingAndHidesTheGatewaysText() {
        stubCount("2");
        stub("VCF_EXCERPT", aResponse().withStatus(500).withBody("SECRET-BODY"));
        ToolResult failed = load("{\"genes\":[\"FTO\"]}", turn());
        assertTrue(failed.error() && failed.content().contains("500") && !failed.content().contains("SECRET-BODY"), failed.content());

        stub("VCF_EXCERPT", aResponse().withFixedDelay(2000).withBody(VCF));
        ToolResult slow = load("{\"genes\":[\"FTO\"]}", turn());
        assertTrue(slow.error() && slow.content().contains("took too long"), slow.content());
        assertTrue(workbench.files.isEmpty());
        assertEquals(2, capture.of("workbench.variants.load").size());
    }

    @Test
    void moreRowsThanTheLimitLoadsNothing() {
        stubCount("2");
        stubExcerpt(VCF);

        ToolResult result = tools(100, 2, 2).call("load_variants", args("{\"genes\":[\"FTO\"]}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("fewer genes"), result.content());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void aGenomicFilterOnTheScreenThatIsNotUsedIsReported() {
        stubCount("2");
        stubExcerpt(VCF);

        ToolResult result = load("{\"genes\":[\"FTO\"]}", turn(new GenomicFilter("Gene_with_variant", List.of("BRCA1"), null, null)));

        assertTrue(result.content().contains("genomic filters on the researcher's screen were not used"), result.content());
        assertFalse(server.getAllServeEvents().getFirst().getRequest().getBodyAsString().contains("BRCA1"));
    }

    @Test
    void theSameGenesAgainUseTheFileAlreadyLoaded() {
        stubCount("2");
        stubExcerpt(VCF);
        load("{\"genes\":[\"FTO\",\"MC4R\"]}", turn());

        ToolResult again = load("{\"genes\":[\"MC4R\",\"FTO\"]}", turn());

        assertTrue(again.content().contains("already_loaded"), again.content());
        assertEquals(2, requests());
    }

    @Test
    void loadsCountTowardTheLimitForTheMessage() {
        stubCount("2");
        stubExcerpt(VCF);
        WorkbenchTools one = tools(100, 1000, 1);
        TurnState state = turn();
        one.call("load_variants", args("{\"genes\":[\"FTO\"]}"), CALLER, state);

        ToolResult second = one.call("load_variants", args("{\"genes\":[\"MC4R\"]}"), CALLER, state);

        assertTrue(second.error());
        assertEquals(2, requests());
    }

    @Test
    void theAuditEventNamesTheGenesAndCounts() {
        stubCount("2");
        stubExcerpt(VCF);

        load("{\"genes\":[\"FTO\"]}", turn());

        String event = capture.json();
        assertEquals(List.of("workbench.variants.load"), capture.actions());
        assertTrue(event.contains("\"genes\":[\"FTO\"]") && event.contains("\"row_count\":3"), event);
    }

    @Test
    void genesFoundInAnEarlierTurnStayUsable() {
        TurnState state = new TurnState(null);
        EarlierTurns.learnInto(
            state,
            List.of(
                new ConversationTurn(
                    "is FTO there?", "Yes.",
                    List.of(
                        new ConversationTurn.ToolOutput(
                            "search_genes", "{}", "{\"genes\":[{\"search\":\"FTO\",\"gene\":\"FTO\",\"similar\":[]}]}"
                        )
                    ), null
                )
            )
        );
        assertEquals(Optional.of("FTO"), state.knownGene("fto"));
    }

    /** Keeps each loaded file as text. */
    private static final class MemoryWorkbench implements AnalysisWorkbench {

        final Map<String, String> files = new LinkedHashMap<>();
        final Map<String, Long> rows = new LinkedHashMap<>();

        @Override
        public List<String> loadData(String owner, String name, InputStream content) {
            try (content) {
                String text = new String(content.readAllBytes(), StandardCharsets.UTF_8);
                files.put(name, text);
                return header(text);
            } catch (IOException e) {
                throw new WorkbenchException("The data could not be loaded.");
            }
        }

        private static List<String> header(String text) {
            return List.of(text.substring(0, text.indexOf('\n')).split(","));
        }

        @Override
        public void setRowCount(String owner, String name, long count) {
            rows.put(name, count);
        }

        @Override
        public Optional<LoadedFile> useData(String owner, String name) {
            return Optional.ofNullable(files.get(name)).map(text -> new LoadedFile(header(text), rows.getOrDefault(name, -1L)));
        }

        @Override
        public CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DataSchema schema(String owner) {
            return new DataSchema(List.of());
        }

        @Override
        public void close(String owner) {}

        @Override
        public void resetKernel(String owner, String conversationId) {}

        @Override
        public void closeAll() {}
    }

    @Test
    void whatWasLoadedIsNotedForAReportWithTheFiltersItUsed() {
        stubCount("2");
        stubExcerpt(VCF);

        load("{\"genes\":[\"FTO\"],\"severity\":[\"HIGH\"]}", turn());

        LoadedData noted = logs.forKey(new ConversationStore.Key(CALLER.owner(), "conv-1")).loads().getFirst();
        assertTrue(noted.file().startsWith("variants-"));
        assertEquals(
            List.of("`" + SEX + "` is one of: `Female`", "`Gene_with_variant` is one of: `FTO`", "`Variant_severity` is one of: `HIGH`"),
            noted.filters()
        );
    }
}
