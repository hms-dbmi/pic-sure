package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilterType;
import edu.harvard.hms.dbmi.avillach.ai.audit.AuditCapture;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.CohortLoader;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolResult;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConversationEntry.ToolResultEntry;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.DataSchema;
import edu.harvard.hms.dbmi.avillach.ai.workbench.LoadedFile;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code load_cohort}: the gateway's submit, poll and fetch as the researcher, the caps, and what the model and the browser are told. */
class LoadCohortTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CALLER = new CallerContext("Bearer researcher-jwt", "req-1", "user-1", "authorized");
    private static final String AGE = "\\phs1\\demo\\age\\";
    private static final String SEX = "\\phs1\\demo\\sex\\";
    private static final String BMI = "\\phs1\\demo\\bmi\\";
    private static final String HEIGHT = "\\phs1\\demo\\height\\";
    private static final String CANARY = "CANARY-patient-value";
    private static final String CSV = "patient_id,age\n1," + CANARY + "\n2,41\n3,67\n";
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private static final ChatRequest REQUEST = new ChatRequest("load it", "conv-1", "req-1", queryJson(), null, null);

    private WireMockServer server;
    private CapturingWorkbench workbench;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        WireMock.configureFor(server.port());
        workbench = new CapturingWorkbench();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private CohortLoader loader(long maxRows, long maxBytes, Duration submit, Duration poll, Duration fetch) {
        return new CohortLoader(
            server.baseUrl(), Duration.ofSeconds(2), new CohortLoader.Limits(maxRows, maxBytes, submit, poll, Duration.ofMillis(20), fetch),
            capture.audit
        );
    }

    private CohortLoader loader() {
        return loader(1000, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    private final AuditCapture capture = new AuditCapture();
    private final CellLogStore logs = new CellLogStore(Duration.ofHours(1), 100);

    private WorkbenchTools tools(CohortLoader loader) {
        return new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3, loader, 2, logs);
    }

    private List<String> loggedFiles() {
        return logs.forKey(new ConversationStore.Key(CALLER.owner(), "conv-1")).files();
    }

    private void stubHappyPath(String csv) {
        server
            .stubFor(
                post(urlEqualTo("/hpds/auth/query")).willReturn(
                    aResponse().withHeader("Content-Type", "application/json").withStatus(200)
                        .withBody("{\"picsureResultId\":\"" + ID + "\"}")
                )
            );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withStatus(200).withBody("{\"status\":\"AVAILABLE\"}")
            )
        );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/result"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/plain").withBody(csv))
        );
    }

    /** The file name the loader derived from the query it last submitted, read back from what the gateway received. */
    private String submittedFile() {
        return CohortLoader.fileFor(args(server.findAll(postRequestedFor(urlEqualTo("/hpds/auth/query"))).getLast().getBodyAsString()));
    }

    /** A turn that has seen the researcher's query (age selected, sex filtered) and, optionally, paths from search results. */
    private TurnState turn(String... shown) {
        ProposeQueryInput query = new ProposeQueryInput(
            List.of(AGE), new ProposeQueryInput.Filter(PhenotypicFilterType.FILTER, SEX, Set.of("Female"), null, null, null), null
        );
        TurnState state = new TurnState(query);
        state.owner = CALLER.owner();
        state.conversationId = "conv-1";
        state.workbenchOffered = true;
        for (String path : shown) {
            state.conceptPaths.learnFrom(JSON.valueToTree(Map.of("conceptPath", path)));
        }
        state.conceptPaths.learnFrom(ChatStateValidator.toJson(query));
        return state;
    }

    /** The query the researcher has on screen, as the request carries it. */
    private static JsonNode queryJson() {
        return args(
            "{\"select\":[\"\\\\phs1\\\\demo\\\\age\\\\\"],\"phenotypicClause\":{\"phenotypicFilterType\":\"FILTER\","
                + "\"conceptPath\":\"\\\\phs1\\\\demo\\\\sex\\\\\",\"values\":[\"Female\"]}}"
        );
    }

    private static JsonNode args(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- offered only with the loader ----

    @Test
    void loadCohortIsOfferedOnlyWhenALoaderIsConfigured() {
        assertFalse(
            new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3).definitions().stream()
                .anyMatch(d -> d.name().equals("load_cohort"))
        );
        assertTrue(tools(loader()).definitions().stream().anyMatch(d -> d.name().equals("load_cohort")));
    }

    @Test
    void aTurnWithNoLoaderRefusesALoadCohortCallAndReachesNoGateway() {
        ToolResult result =
            new WorkbenchTools(workbench, JSON, 5, Duration.ofSeconds(30), 3).call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.content().startsWith("Unknown tool"), result.content());
        assertTrue(server.getAllServeEvents().isEmpty());
    }

    // ---- the happy path ----

    @Test
    void theCurrentQueryIsSubmittedAsADataframeWithTheCallersTokenAndTheCsvIsWrittenUnderItsQueryId() {
        stubHappyPath(CSV);
        TurnState state = turn(AGE);

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, state);

        assertFalse(result.error(), result.content());
        server.verify(
            postRequestedFor(urlEqualTo("/hpds/auth/query")).withHeader("Authorization", equalTo("Bearer researcher-jwt")).withRequestBody(
                equalToJson(
                    "{\"query\":{\"select\":[\"\\\\phs1\\\\demo\\\\age\\\\\",\"\\\\phs1\\\\demo\\\\sex\\\\\"],\"phenotypicClause\":"
                        + "{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":\"\\\\phs1\\\\demo\\\\sex\\\\\",\"values\":[\"Female\"]},"
                        + "\"expectedResultType\":\"DATAFRAME\"}}",
                    true, true
                )
            )
        );
        server.verify(
            getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/status")).withHeader("Authorization", equalTo("Bearer researcher-jwt"))
        );
        server.verify(
            getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/result")).withHeader("Authorization", equalTo("Bearer researcher-jwt"))
        );
        // Named by a hash of its query so two cohorts do not collide, and the sink got the bytes as they came.
        assertEquals(3, workbench.rowCounts.get(submittedFile()), "the loader tells the session the rows it counted");
        assertEquals(List.of(submittedFile()), List.copyOf(workbench.files.keySet()));
        assertEquals(CSV, workbench.files.get(submittedFile()));
        assertEquals(List.of(new CohortLoad(3, 2)), state.cohortLoads);
    }

    @Test
    void theModelSeesCountsColumnNamesAndTheFileNameOnlyNeverAValue() throws IOException {
        stubHappyPath(CSV);

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        JsonNode content = JSON.readTree(result.content()).path("untrusted_sandbox_output");
        assertEquals(3, content.path("rows").asInt());
        assertEquals(2, content.path("columns").asInt());
        assertEquals("[\"patient_id\",\"age\"]", content.path("column_names").toString());
        assertEquals(submittedFile(), content.path("path").asText());
        assertEquals(4, content.size());
        assertFalse(result.content().contains(CANARY));
    }

    @Test
    void aFilterChangedEarlierInTheSameTurnIsTheOneLoaded() {
        stubHappyPath(CSV);
        String narrowed = "{\"query\":{\"phenotypicClause\":{\"phenotypicFilterType\":\"FILTER\",\"conceptPath\":"
            + "\"\\\\phs1\\\\demo\\\\sex\\\\\",\"values\":[\"Male\"]}}}";
        Harness harness = new Harness(tools(loader()), toolCall("propose_query", narrowed), toolCall("load_cohort", "{}"), done("Loaded."));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        String submitted = server.findAll(postRequestedFor(urlEqualTo("/hpds/auth/query"))).getLast().getBodyAsString();
        assertEquals("[\"Male\"]", args(submitted).path("query").path("phenotypicClause").path("values").toString(), submitted);
    }

    @Test
    void anExtraSelectedPathTheModelWasShownIsAddedAndCanonicalised() {
        stubHappyPath(CSV);
        String bmi = "\\phs1\\demo\\bmi\\";

        tools(loader()).call("load_cohort", args("{\"select\":[\"\\\\\\\\phs1\\\\\\\\demo\\\\\\\\bmi\\\\\\\\\"]}"), CALLER, turn(bmi));

        server.verify(
            postRequestedFor(urlEqualTo("/hpds/auth/query"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath("$.query.select[1]", equalTo(bmi)))
        );
    }

    @Test
    void anUnseenConceptPathIsRefusedBeforeAnyGatewayCall() {
        stubHappyPath(CSV);
        TurnState state = turn();

        ToolResult result =
            tools(loader()).call("load_cohort", args("{\"select\":[\"\\\\\\\\invented\\\\\\\\path\\\\\\\\\"]}"), CALLER, state);

        assertTrue(result.error());
        assertTrue(result.content().startsWith("Unknown concept path"), result.content());
        assertTrue(server.getAllServeEvents().isEmpty());
        assertTrue(workbench.files.isEmpty());
        assertTrue(state.cohortLoads.isEmpty());
    }

    // ---- gateway failures ----

    @Test
    void a401And403GiveTheAccessDeniedErrorAndLoadNothing() {
        for (int status : new int[] {401, 403}) {
            server.resetAll();
            server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(status)));
            TurnState state = turn();

            ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, state);

            assertTrue(result.error());
            assertTrue(
                result.content().startsWith(status == 401 ? "The researcher's login is no longer valid" : "Access denied"), result.content()
            );
            assertTrue(workbench.files.isEmpty());
            assertTrue(state.cohortLoads.isEmpty());
        }
    }

    @Test
    void aDeniedResultFetchIsAccessDeniedToo() {
        stubHappyPath(CSV);
        server.stubFor(get(urlEqualTo("/hpds/auth/query/" + ID + "/result")).willReturn(aResponse().withStatus(403)));

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.content().startsWith("Access denied"), result.content());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void theSubmitStepTimesOutAndIsNamed() {
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withFixedDelay(1500)
                    .withBody("{\"picsureResultId\":\"" + ID + "\"}")
            )
        );

        ToolResult result = tools(loader(1000, 1_000_000, Duration.ofMillis(300), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("timed out at the submit step"), result.content());
    }

    @Test
    void thePollStepTimesOutWhenTheQueryNeverFinishesAndIsNamed() {
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"picsureResultId\":\"" + ID + "\"}"))
        );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"PENDING\"}"))
        );

        ToolResult result = tools(loader(1000, 1_000_000, Duration.ofSeconds(2), Duration.ofMillis(200), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("timed out at the poll step"), result.content());
        server.verify(0, getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/result")));
    }

    @Test
    void aQueryThatReportsErrorStopsThePollAndNamesIt() {
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"picsureResultId\":\"" + ID + "\"}"))
        );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"ERROR\"}"))
        );

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.content().contains("failed at the poll step"), result.content());
    }

    @Test
    void theFetchStepTimesOutAndIsNamedAndLoadsNothing() {
        stubHappyPath(CSV);
        server.stubFor(get(urlEqualTo("/hpds/auth/query/" + ID + "/result")).willReturn(aResponse().withFixedDelay(1500).withBody(CSV)));

        ToolResult result = tools(loader(1000, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofMillis(300)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.content().contains("timed out at the fetch step"), result.content());
        assertTrue(workbench.files.isEmpty());
    }

    @Test
    void aQueryIdThatIsNotAFileSafeNameIsRefusedAndNothingIsFetched() {
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"picsureResultId\":\"../../etc/x\"}"))
        );

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.content().contains("submit step"), result.content());
        assertEquals(1, server.getAllServeEvents().size());
    }

    // ---- failures that leave the session alone, retries and bounds ----

    @Test
    void aBodyThatStallsAfterTheHeadersIsATimeoutAtTheFetchStepAndLeavesTheSessionsFilesAlone() throws Exception {
        workbench.files.put("earlier.csv", "patient_id,age\n9,50\n");
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            Thread acceptor = Thread.ofVirtual().start(() -> serveStallingGateway(socket));
            CohortLoader stalling = new CohortLoader(
                "http://localhost:" + socket.getLocalPort(), Duration.ofSeconds(2),
                new CohortLoader.Limits(
                    1000, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofMillis(20), Duration.ofMillis(300)
                ), capture.audit
            );

            ToolResult result = tools(stalling).call("load_cohort", args("{}"), CALLER, turn());

            assertTrue(result.error());
            assertTrue(result.content().contains("timed out at the fetch step"), result.content());
            assertFalse(result.content().contains("scratch"), result.content());
            assertEquals(1, workbench.failedLoads, "the stall happened while the file was being read, not before");
            assertEquals(List.of("earlier.csv"), List.copyOf(workbench.files.keySet()));
            acceptor.interrupt();
        }
    }

    /** Answers submit and status at once, then sends a result's headers and a few bytes and goes quiet. */
    private static void serveStallingGateway(java.net.ServerSocket socket) {
        try {
            while (!socket.isClosed()) {
                java.net.Socket client = socket.accept();
                Thread.ofVirtual().start(() -> {
                    try (client) {
                        String request = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream())).readLine();
                        java.io.OutputStream out = client.getOutputStream();
                        String json = "Content-Type: application/json\r\nConnection: close\r\n";
                        String body;
                        if (request.startsWith("POST")) {
                            body = "{\"picsureResultId\":\"" + ID + "\"}";
                        } else if (request.contains("/status")) {
                            body = "{\"status\":\"AVAILABLE\"}";
                        } else {
                            out.write(
                                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 1000\r\n\r\npatient_id,age\n1,4".getBytes()
                            );
                            out.flush();
                            Thread.sleep(3000);
                            return;
                        }
                        out.write(("HTTP/1.1 200 OK\r\n" + json + "Content-Length: " + body.length() + "\r\n\r\n" + body).getBytes());
                        out.flush();
                    } catch (IOException | InterruptedException ignored) {
                        // The test is over.
                    }
                });
            }
        } catch (IOException ignored) {
            // The socket was closed.
        }
    }

    @Test
    void aLastRowWithoutALineEndCountsAgainstTheRowCap() {
        stubHappyPath("patient_id,age\n1,40\n2,41\n3,42\n4,43");

        ToolResult over = tools(loader(3, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(over.error());
        assertTrue(over.content().contains("more than 3 rows"), over.content());
        assertTrue(workbench.files.isEmpty());

        stubHappyPath("patient_id,age\n1,40\n2,41\n3,42");
        ToolResult exactly = tools(loader(3, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertFalse(exactly.error(), exactly.content());
    }

    @Test
    void aResultTheStatusCallSaysIsOverTheByteCapIsRefusedBeforeAnythingIsFetched() {
        stubHappyPath(CSV);
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"AVAILABLE\",\"sizeInBytes\":5000}")
            )
        );

        ToolResult result = tools(loader(1000, 1000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("larger than the 1000-byte limit"), result.content());
        server.verify(0, getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/result")));
    }

    @Test
    void aServerErrorOnOnePollIsRetriedAndTheLoadStillSucceeds() {
        stubHappyPath(CSV);
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).inScenario("flaky").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(503)).willSetStateTo("recovered")
        );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).inScenario("flaky").whenScenarioStateIs("recovered")
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"AVAILABLE\"}"))
        );

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertFalse(result.error(), result.content());
        server.verify(2, getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/status")));
    }

    @Test
    void aPollThatKeepsAnsweringAServerErrorEndsAtTheDeadlineNamingTheStatus() {
        stubHappyPath(CSV);
        server.stubFor(get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).willReturn(aResponse().withStatus(503)));

        ToolResult result = tools(loader(1000, 1_000_000, Duration.ofSeconds(2), Duration.ofMillis(300), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("kept answering 503"), result.content());
    }

    @Test
    void aServerErrorOnSubmitNamesTheStatus() {
        server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(502)));

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("submit step: the query service answered 502"), result.content());
    }

    @Test
    void aStatusCallThatHangsDoesNotOutlastThePollTimeout() {
        stubHappyPath(CSV);
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"AVAILABLE\"}").withFixedDelay(3000)
            )
        );
        long started = System.nanoTime();

        ToolResult result = tools(loader(1000, 1_000_000, Duration.ofSeconds(5), Duration.ofMillis(400), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 2000, "the call was cut at what was left of the timeout");
        assertTrue(result.content().contains("timed out at the poll step"), result.content());
    }

    @Test
    void failedLoadsCountAgainstThePerTurnCap() {
        server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(500)));
        TurnState state = turn();
        WorkbenchTools tools = tools(loader());

        tools.call("load_cohort", args("{}"), CALLER, state);
        tools.call("load_cohort", args("{}"), CALLER, state);
        ToolResult third = tools.call("load_cohort", args("{}"), CALLER, state);

        assertTrue(third.error());
        assertTrue(third.content().contains("limit on load_cohort calls"), third.content());
        server.verify(2, postRequestedFor(urlEqualTo("/hpds/auth/query")));
    }

    // ---- the same query again ----

    @Test
    void askingForAQueryAlreadyLoadedReturnsItsColumnsFlaggedAndReachesNoGateway() throws IOException {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, turn());
        String file = submittedFile();
        server.resetRequests();
        TurnState state = turn();

        ToolResult again = tools.call("load_cohort", args("{}"), CALLER, state);

        assertFalse(again.error(), again.content());
        JsonNode content = JSON.readTree(again.content()).path("untrusted_sandbox_output");
        assertTrue(content.path("already_loaded").asBoolean());
        assertEquals(3, content.path("rows").asInt());
        assertEquals(2, content.path("columns").asInt());
        assertEquals("[\"patient_id\",\"age\"]", content.path("column_names").toString());
        assertEquals(file, content.path("path").asText());
        assertFalse(again.content().contains(CANARY), "names only");
        assertTrue(server.getAllServeEvents().isEmpty(), "no gateway call");
        assertEquals(List.of(file), List.copyOf(workbench.files.keySet()), "no second copy");
        assertEquals(0, state.cohortLoadAttempts);
        assertTrue(state.cohortLoads.isEmpty());
    }

    @Test
    void aLoadNotesTheCohortFileInTheConversationsCellLogForTheDownloadHeader() {
        stubHappyPath(CSV);

        tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(List.of(submittedFile()), loggedFiles());
    }

    @Test
    void askingForTheSameQueryAgainNotesTheFileOnce() {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, turn());

        tools.call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(List.of(submittedFile()), loggedFiles());
    }

    @Test
    void aFailedLoadNotesNoFile() {
        server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(500)));

        tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(List.of(), loggedFiles());
    }

    @Test
    void aDifferentQueryLoadsAnotherFileBesideTheFirst() {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());

        assertFalse(tools.call("load_cohort", args("{}"), CALLER, turn(BMI)).error());
        ToolResult other = tools.call("load_cohort", args("{\"select\":[\"" + BMI.replace("\\", "\\\\") + "\"]}"), CALLER, turn(BMI));

        assertFalse(other.error(), other.content());
        assertFalse(other.content().contains("already_loaded"), other.content());
        assertEquals(2, workbench.files.size());
        server.verify(2, postRequestedFor(urlEqualTo("/hpds/auth/query")));
    }

    @Test
    void theFileNameDependsOnlyOnTheQuery() {
        JsonNode a = args("{\"query\":{\"select\":[\"x\"]}}");
        assertEquals(CohortLoader.fileFor(a), CohortLoader.fileFor(args("{\"query\":{\"select\":[\"x\"]}}")));
        assertFalse(CohortLoader.fileFor(a).equals(CohortLoader.fileFor(args("{\"query\":{\"select\":[\"y\"]}}"))));
        assertTrue(edu.harvard.hms.dbmi.avillach.ai.workbench.ScratchStorage.isValidFileName(CohortLoader.fileFor(a)));
    }

    // ---- caps and cancel ----

    @Test
    void aResultOverTheByteCapAbortsTheLoadAndNothingStays() {
        stubHappyPath(CSV);

        ToolResult result = tools(loader(1000, 20, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("larger than the 20-byte limit"), result.content());
        assertTrue(workbench.files.isEmpty(), "the partial file must not be kept");
        assertEquals(1, workbench.failedLoads);
    }

    @Test
    void aResultOverTheRowCapAbortsTheLoadAndNothingStays() {
        stubHappyPath(CSV);

        ToolResult result = tools(loader(2, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertTrue(result.error());
        assertTrue(result.content().contains("more than 2 rows"), result.content());
        assertTrue(workbench.files.isEmpty());
        assertEquals(1, workbench.failedLoads);
    }

    @Test
    void aCohortExactlyAtTheRowCapLoads() {
        stubHappyPath(CSV);

        ToolResult result = tools(loader(3, 1_000_000, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertFalse(result.error(), result.content());
    }

    @Test
    void aLoadCancelledByAnInterruptAbortsAndNothingStays() {
        stubHappyPath(CSV);
        Thread.currentThread().interrupt();
        try {
            // The first poll answers AVAILABLE at once, so the interrupt is seen in the stream; the load stops and loads nothing.
            ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

            assertTrue(result.error());
            assertTrue(result.content().contains("cancelled"), result.content());
            assertTrue(workbench.files.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void theLoadCountsAFinalLineWithNoLineEndAndAHeaderOnlyFileHasNoRows() throws IOException {
        for (Object[] expected : new Object[][] {{"a,b\n1,2\n3,4", 2L}, {"a,b\n", 0L}, {"a,b", 0L}, {"a,b\n1,2\n", 1L}}) {
            CohortLoader.CountedCsv csv = new CohortLoader.CountedCsv(
                new java.io.ByteArrayInputStream(((String) expected[0]).getBytes(StandardCharsets.UTF_8)), 1000, 1000
            );
            csv.readAllBytes();
            assertEquals(expected[1], csv.rows(), (String) expected[0]);
        }
    }

    // ---- per-turn cap and nothing to load ----

    @Test
    void theLoadsPerTurnCapIsEnforced() {
        stubHappyPath(CSV);
        TurnState state = turn(BMI, HEIGHT);
        WorkbenchTools tools = tools(loader());

        // Three different queries: asking for one already loaded is not a load, so it would never reach the cap.
        assertFalse(tools.call("load_cohort", args("{}"), CALLER, state).error());
        assertFalse(tools.call("load_cohort", args("{\"select\":[\"" + BMI.replace("\\", "\\\\") + "\"]}"), CALLER, state).error());
        ToolResult third = tools.call("load_cohort", args("{\"select\":[\"" + HEIGHT.replace("\\", "\\\\") + "\"]}"), CALLER, state);

        assertTrue(third.error());
        assertTrue(third.content().contains("limit on load_cohort"), third.content());
        assertEquals(2, state.cohortLoads.size());
    }

    @Test
    void aTurnWithNoSelectedVariablesAndNoneNamedLoadsNothing() {
        TurnState state = new TurnState(null);
        state.owner = CALLER.owner();

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, state);

        assertTrue(result.error());
        assertTrue(result.content().startsWith("There is nothing to load"), result.content());
        assertTrue(server.getAllServeEvents().isEmpty());
    }

    // ---- the reply ----

    @Test
    void theReplyCarriesOneCohortLoadPerCohortFromTheFileAndNoneForATurnThatLoadedNothing() {
        stubHappyPath(CSV);
        // The model claims other numbers in its words; the reply's counts come from the file.
        Harness loads = new Harness(tools(loader()), toolCall("load_cohort", "{}"), done("I loaded 999999 rows and 50 columns."));
        ChatResponse response = loads.loop.handleWorkbench(REQUEST, CALLER);

        assertEquals(List.of(new CohortLoad(3, 2)), response.cohortLoads());

        Harness none = new Harness(tools(loader()), done("hello"));
        assertNull(none.loop.handleWorkbench(REQUEST, CALLER).cohortLoads());
    }

    @Test
    void aLoadThatSucceededIsKeptWithTheTurnSoALaterTurnCanSeeItHappened() {
        stubHappyPath(CSV);
        Harness harness = new Harness(tools(loader()), toolCall("load_cohort", "{}"), done("Loaded."));

        harness.loop.handleWorkbench(REQUEST, CALLER);

        ConversationTurn.ToolOutput stored =
            harness.store.turns(new ConversationStore.Key(CALLER.owner(), "conv-1")).get(0).toolResults().get(0);
        assertEquals("load_cohort", stored.toolName());
        assertTrue(stored.content().contains("\"rows\":3"), stored.content());
        assertFalse(stored.content().contains(CANARY));
    }

    @Test
    void aFailedLoadLeavesNoCohortLoadInTheReply() {
        server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(403)));
        Harness harness = new Harness(tools(loader()), toolCall("load_cohort", "{}"), done("You do not have access."));

        ChatResponse response = harness.loop.handleWorkbench(REQUEST, CALLER);

        assertNull(response.cohortLoads());
        assertTrue(harness.model.lastToolResult.startsWith("Access denied"), harness.model.lastToolResult);
    }

    @Test
    void theToolIsOfferedOnTheWorkbenchEndpointOnly() {
        Harness plain = new Harness(tools(loader()), done("ok"));
        plain.loop.handle(REQUEST, CALLER);
        assertFalse(plain.model.lastToolNames.contains("load_cohort"), plain.model.lastToolNames.toString());

        Harness workbenchTurn = new Harness(tools(loader()), done("ok"));
        workbenchTurn.loop.handleWorkbench(REQUEST, CALLER);
        assertTrue(workbenchTurn.model.lastToolNames.contains("load_cohort"), workbenchTurn.model.lastToolNames.toString());
        assertTrue(workbenchTurn.model.lastSystemPrompt.contains("load_cohort"));
    }

    // ---- nothing reaches a log ----

    @Test
    void theCsvBodyIsNotWrittenToAnyLogAtDebugLevelOnASuccessOrAFailedLoad() {
        ch.qos.logback.classic.Logger root =
            (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ch.qos.logback.classic.Level before = root.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        root.setLevel(ch.qos.logback.classic.Level.DEBUG);
        root.addAppender(appender);
        try {
            stubHappyPath(CSV);
            tools(loader()).call("load_cohort", args("{}"), CALLER, turn());
            tools(loader(1000, 20, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
                .call("load_cohort", args("{}"), CALLER, turn());
        } finally {
            root.detachAppender(appender);
            root.setLevel(before);
        }
        assertFalse(appender.list.isEmpty(), "the capture saw no log lines, so it proves nothing");
        for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains(CANARY), event.getFormattedMessage());
            assertTrue(event.getThrowableProxy() == null || !event.getThrowableProxy().getMessage().contains(CANARY));
        }
    }

    // ---- the audit event ----

    @Test
    void aLoadGivesOneAuditEventWithTheUserTheQueryAndTheCountsAndNoValue() {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());

        tools.call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(1, capture.events.size());
        Map<String, Object> event = capture.of("workbench.cohort.load").getFirst().getMetadata();
        assertEquals(Set.of("user_id", "query_id", "concept_paths", "row_count", "column_count", "outcome"), event.keySet());
        assertEquals(ID, event.get("query_id"));
        assertEquals(List.of(AGE, SEX), event.get("concept_paths"));
        assertEquals(3L, event.get("row_count"));
        assertEquals(2, event.get("column_count"));
        assertEquals("success", event.get("outcome"));
        assertFalse(capture.json().contains(CANARY), capture.json());
        assertFalse(capture.json().contains("Female"), "a filter's values are not recorded");
        assertFalse(capture.json().contains("researcher-jwt"));
    }

    @Test
    void aFailedLoadGivesOneAuditEventWithNoCounts() {
        stubHappyPath(CSV);

        tools(loader(1000, 20, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)))
            .call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(1, capture.events.size());
        Map<String, Object> event = capture.of("workbench.cohort.load").getFirst().getMetadata();
        assertEquals(Set.of("user_id", "query_id", "concept_paths", "outcome"), event.keySet());
        assertEquals("failure", event.get("outcome"));
    }

    @Test
    void aFileNameIsAFixedFunctionOfTheQueryText() {
        // A known answer, so the naming rule cannot change unnoticed: the first 8 hex characters of SHA-256 over the query's JSON.
        assertEquals("cohort-a93b68f9.csv", CohortLoader.fileFor(args("{\"query\":{\"select\":[\"x\"]}}")));
    }

    @Test
    void aLoadThatFindsTheNameTakenAfterAnotherLoadFinishedFirstAnswersFromThatFile() throws IOException {
        stubHappyPath(CSV);
        workbench.racedByAnotherLoad = true;

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertFalse(result.error(), result.content());
        JsonNode content = JSON.readTree(result.content()).path("untrusted_sandbox_output");
        assertTrue(content.path("already_loaded").asBoolean());
        assertEquals(1, content.path("rows").asInt());
    }

    @Test
    void aCacheHitIsServedEvenAfterThePerTurnCapIsReached() {
        stubHappyPath(CSV);
        TurnState state = turn(BMI, HEIGHT);
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, state);
        tools.call("load_cohort", args("{\"select\":[\"" + BMI.replace("\\", "\\\\") + "\"]}"), CALLER, state);
        assertTrue(tools.call("load_cohort", args("{\"select\":[\"" + HEIGHT.replace("\\", "\\\\") + "\"]}"), CALLER, state).error());

        ToolResult again = tools.call("load_cohort", args("{}"), CALLER, state);

        assertFalse(again.error(), again.content());
        assertTrue(again.content().contains("already_loaded"), again.content());
    }

    @Test
    void aFailedLoadCanBeRetriedAndThenLoads() {
        stubHappyPath(CSV);
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query")).inScenario("retry").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(500)).willSetStateTo("up")
        );
        server.stubFor(
            post(urlEqualTo("/hpds/auth/query")).inScenario("retry").whenScenarioStateIs("up")
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"picsureResultId\":\"" + ID + "\"}"))
        );
        TurnState state = turn();
        WorkbenchTools tools = tools(loader());

        assertTrue(tools.call("load_cohort", args("{}"), CALLER, state).error());
        ToolResult retry = tools.call("load_cohort", args("{}"), CALLER, state);

        assertFalse(retry.error(), retry.content());
        assertFalse(retry.content().contains("already_loaded"), retry.content());
        assertEquals(1, workbench.files.size());
    }

    @Test
    void aResetOnOneStatusCallIsRetriedAndTheLoadStillSucceeds() {
        stubHappyPath(CSV);
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).inScenario("reset").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER))
                .willSetStateTo("recovered")
        );
        server.stubFor(
            get(urlEqualTo("/hpds/auth/query/" + ID + "/status")).inScenario("reset").whenScenarioStateIs("recovered")
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("{\"status\":\"AVAILABLE\"}"))
        );

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, turn());

        assertFalse(result.error(), result.content());
        server.verify(2, getRequestedFor(urlEqualTo("/hpds/auth/query/" + ID + "/status")));
    }

    @Test
    void aPollIntervalAtTheEdgesOfTheRangeIsAccepted() {
        for (Duration ok : List.of(Duration.ofMillis(10), Duration.ofSeconds(10))) {
            new CohortLoader.Limits(10, 10, Duration.ofSeconds(1), Duration.ofSeconds(1), ok, Duration.ofSeconds(1));
        }
    }

    @Test
    void aPollIntervalOutsideTenMillisecondsToTenSecondsIsRefusedAtStartup() {
        for (Duration bad : List.of(Duration.ofMillis(1), Duration.ofSeconds(11))) {
            org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new CohortLoader.Limits(10, 10, Duration.ofSeconds(1), Duration.ofSeconds(1), bad, Duration.ofSeconds(1)),
                bad.toString()
            );
        }
    }

    @Test
    void theImageNeverWritesAHeapDump() throws IOException {
        String dockerfile = java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("basedir", "."), "Dockerfile"));
        assertTrue(dockerfile.contains("-XX:-HeapDumpOnOutOfMemoryError"));
        assertFalse(dockerfile.contains("+HeapDumpOnOutOfMemoryError"));
    }

    // ---- with a paper, the researcher hears what is about to be loaded first ----

    private static final String UPDATE_FIRST =
        "Send the researcher an update first: call update_user with the cohort and how each variable matches, then load.";

    private TurnState paperTurn() {
        TurnState state = turn();
        state.paper = new Paper("paper-1", new edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText(List.of("text")));
        return state;
    }

    @Test
    void withAPaperALoadBeforeAnUpdateIsRefusedAndCallsNoGateway() {
        stubHappyPath(CSV);
        TurnState state = paperTurn();

        ToolResult result = tools(loader()).call("load_cohort", args("{}"), CALLER, state);

        assertTrue(result.error());
        assertEquals(UPDATE_FIRST, result.content());
        assertTrue(server.getAllServeEvents().isEmpty());
        assertEquals(0, state.cohortLoadAttempts, "a refusal is not an attempt");
    }

    @Test
    void anUpdateThenALoadInOneRoundLoads() {
        stubHappyPath(CSV);
        ConversationStore conversations = ToolUseLoopService.newConversationStore();
        PaperStore papers = new PaperStore(conversations);
        ConversationStore.Key key = new ConversationStore.Key(CALLER.owner(), "conv-1");
        conversations.open(key);
        papers.putIfAbsent(key, new Paper("paper-1", new edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText(List.of("text"))));
        FakeModel model = new FakeModel(
            new ModelTurnResult(
                false, null,
                List.of(
                    new RequestedToolCall("call-1", "update_user", "{\"message\":\"Loading age and sex.\"}"),
                    new RequestedToolCall("call-2", "load_cohort", "{}")
                ), 10, 5
            ), done("Loaded.")
        );
        ToolUseLoopService loop =
            new ToolUseLoopService(model, new NoGateway(), new ProposeQueryTool(JSON), 8, Set.of(), conversations, tools(loader()), papers);

        ChatResponse response =
            loop.handleWorkbench(new ChatRequest("load it", "conv-1", "req-1", queryJson(), null, null, null, "paper-1"), CALLER);

        assertEquals(1, response.cohortLoads().size());
        assertEquals("Loading age and sex.", response.updates().getFirst().text());
    }

    @Test
    void aCohortAlreadyLoadedNeedsNoUpdate() {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, turn());

        ToolResult again = tools.call("load_cohort", args("{}"), CALLER, paperTurn());

        assertFalse(again.error(), again.content());
        assertTrue(again.content().contains("already_loaded"), again.content());
    }

    @Test
    void withoutAPaperALoadNeedsNoUpdate() {
        stubHappyPath(CSV);

        assertFalse(tools(loader()).call("load_cohort", args("{}"), CALLER, turn()).error());
    }

    @Test
    void anUpdateDoesNotResetTheLoadLimit() {
        server.stubFor(post(urlEqualTo("/hpds/auth/query")).willReturn(aResponse().withStatus(403)));
        TurnState state = turn();
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, state);
        tools.call("load_cohort", args("{}"), CALLER, state);

        assertFalse(tools.call("update_user", args("{\"message\":\"Trying again.\"}"), CALLER, state).error());
        ToolResult third = tools.call("load_cohort", args("{}"), CALLER, state);

        assertTrue(third.content().startsWith("Not loaded: the limit on load_cohort calls"), third.content());
    }

    // ---- fakes ----

    private static ModelTurnResult done(String text) {
        return new ModelTurnResult(true, text, List.of(), 10, 5);
    }

    private static ModelTurnResult toolCall(String tool, String arguments) {
        return new ModelTurnResult(false, null, List.of(new RequestedToolCall("call-" + tool, tool, arguments)), 10, 5);
    }

    private static final class Harness {

        final FakeModel model;
        final ConversationStore store = ToolUseLoopService.newConversationStore();
        final ToolUseLoopService loop;

        Harness(WorkbenchTools tools, ModelTurnResult... turns) {
            model = new FakeModel(turns);
            loop = new ToolUseLoopService(model, new NoGateway(), new ProposeQueryTool(JSON), 8, Set.of(), store, tools);
        }
    }

    private static final class FakeModel implements ConverseModelClient {

        private final Deque<ModelTurnResult> turns;
        List<String> lastToolNames = List.of();
        String lastSystemPrompt;
        String lastToolResult;

        FakeModel(ModelTurnResult... turns) {
            this.turns = new ArrayDeque<>(List.of(turns));
        }

        @Override
        public ModelTurnResult send(String systemPrompt, List<ConversationEntry> history, List<ToolDefinition> tools) {
            lastSystemPrompt = systemPrompt;
            lastToolNames = tools.stream().map(ToolDefinition::name).toList();
            for (ConversationEntry entry : history) {
                if (entry instanceof ToolResultEntry result) {
                    lastToolResult = result.content();
                }
            }
            return turns.size() > 1 ? turns.poll() : turns.peek();
        }
    }

    private static final class NoGateway implements McpToolGateway {

        @Override
        public List<ToolDefinition> listTools(CallerContext caller) {
            return List.of();
        }

        @Override
        public ToolResult callTool(String name, String argumentsJson, CallerContext caller) {
            return ToolResult.success("{}");
        }
    }

    /**
     * Keeps what {@code loadData} is given, as the real one does: a failed or short load gives no file its name and leaves the files
     * already there alone.
     */
    private static final class CapturingWorkbench implements AnalysisWorkbench {

        final Map<String, String> files = new LinkedHashMap<>();
        final Map<String, Long> rowCounts = new LinkedHashMap<>();
        int failedLoads;
        /** Makes the next load behave as if another load of the same query finished first: the file is there and this call is refused. */
        boolean racedByAnotherLoad;

        @Override
        public List<String> loadData(String owner, String name, InputStream content) {
            if (racedByAnotherLoad) {
                files.put(name, "patient_id,age\n1,40\n");
                rowCounts.put(name, 1L);
                throw new WorkbenchException("A file with that name is already in the session, so nothing was written.");
            }
            try (InputStream in = content) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                String text = out.toString(StandardCharsets.UTF_8);
                files.put(name, text);
                return List.of(text.substring(0, text.indexOf('\n')).split(","));
            } catch (IOException e) {
                failedLoads++; // the real workbench leaves earlier files alone and never gives the failed one its name
                throw new WorkbenchException("The data could not be loaded.");
            }
        }

        @Override
        public CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setRowCount(String owner, String name, long rows) {
            rowCounts.put(name, rows);
        }

        @Override
        public java.util.Optional<LoadedFile> useData(String owner, String name) {
            String text = files.get(name);
            if (text == null) {
                return java.util.Optional.empty();
            }
            return java.util.Optional
                .of(new LoadedFile(List.of(text.substring(0, text.indexOf('\n')).split(",")), rowCounts.getOrDefault(name, -1L)));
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
    void whatWasLoadedIsNotedOnceForAReportWithItsFilters() {
        stubHappyPath(CSV);
        WorkbenchTools tools = tools(loader());
        tools.call("load_cohort", args("{}"), CALLER, turn());
        LoadedData expected =
            new LoadedData(submittedFile(), 3, List.of("patient_id", "age"), List.of("`" + SEX + "` is one of: `Female`"));
        CellLog log = logs.forKey(new ConversationStore.Key(CALLER.owner(), "conv-1"));
        assertEquals(List.of(expected), log.loads());

        tools.call("load_cohort", args("{}"), CALLER, turn());

        assertEquals(List.of(expected), log.loads(), "a file used again");
    }
}
