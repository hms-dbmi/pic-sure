package edu.harvard.dbmi.avillach.dictionary.table;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.dictionary.concept.ConceptService;
import edu.harvard.dbmi.avillach.dictionary.concept.model.Concept;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptType;
import edu.harvard.dbmi.avillach.dictionary.concept.model.TableConcept;
import edu.harvard.dbmi.avillach.dictionary.filter.Filter;
import edu.harvard.dbmi.avillach.dictionary.legacysearch.LegacySearchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Table concepts from {@code table_seed.sql}: in concept search, concept detail and the tree, and on the table details endpoint. */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class TableIntegrationTest {

    private static final String MEDICATIONS = "\\phs000007\\medications\\";
    private static final String DIET = "\\phs000007\\diet\\";
    private static final String FHIR_CONDITION = "\\fhir\\condition\\";

    @Container
    static final PostgreSQLContainer<?> databaseContainer = new PostgreSQLContainer<>("postgres:16")
        .withCopyFileToContainer(MountableFile.forClasspathResource("seed.sql"), "/docker-entrypoint-initdb.d/1_seed.sql")
        .withCopyFileToContainer(MountableFile.forClasspathResource("table_seed.sql"), "/docker-entrypoint-initdb.d/2_table_seed.sql");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", databaseContainer::getJdbcUrl);
        registry.add("spring.datasource.username", databaseContainer::getUsername);
        registry.add("spring.datasource.password", databaseContainer::getPassword);
        registry.add("spring.datasource.db", databaseContainer::getDatabaseName);
    }

    @Autowired
    ConceptService conceptService;

    @Autowired
    LegacySearchRepository legacySearchRepository;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void aColumnNameFindsTheTableAndIsReportedAsMatched() {
        TableConcept medications = table(search("dose"), MEDICATIONS);

        assertThat(medications.display()).isEqualTo("Medications");
        assertThat(medications.description()).isEqualTo("Prescriptions recorded at each exam");
        assertThat(medications.matchedColumns()).containsExactly("dose_mg");
    }

    @Test
    void tablesAreMixedWithKeyValueConcepts() {
        List<Concept> results = search("cola");

        assertThat(results).extracting(Concept::type).contains(ConceptType.Continuous, ConceptType.Table);
        assertThat(table(results, DIET).matchedColumns()).containsExactly("cola_cups");
    }

    @Test
    void matchedColumnsMatchAnyWordAndAreEmptyWhenOnlyTheTableMatches() {
        assertThat(table(search("medications drug"), MEDICATIONS).matchedColumns()).containsExactly("drug");
        assertThat(table(search("medications"), MEDICATIONS).matchedColumns()).isEmpty();
    }

    @Test
    void theFhirConditionTableIsFoundByItsColumns() {
        TableConcept condition = table(search("clinical status"), FHIR_CONDITION);

        assertThat(condition.dataset()).isEqualTo("fhir");
        assertThat(condition.matchedColumns())
            .containsExactly("clinicalStatusCode", "clinicalStatusSystem", "verificationStatusCode", "verificationStatusSystem");
    }

    @Test
    void theFhirConditionTableNeedsTheFhirConsent() {
        assertThat(searchWithConsents("condition", "fhir")).extracting(Concept::conceptPath).contains(FHIR_CONDITION);
        assertThat(searchWithConsents("condition", "phs000007.c1")).extracting(Concept::conceptPath).doesNotContain(FHIR_CONDITION);
    }

    @Test
    void fhirConditionDetailHasColumnMetadataFromTheData() throws Exception {
        JsonNode columns = json(
            mockMvc.perform(post("/tables/detail/fhir").contentType(MediaType.TEXT_PLAIN).content(FHIR_CONDITION))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()
        ).path("columns");

        assertThat(columns).hasSize(17);
        assertThat(columns).extracting(c -> c.path("name").asText()).doesNotContain("subjectReference");
        assertThat(columns.get(15).path("name").asText()).isEqualTo("onsetDateTime");
        assertThat(columns.get(15).path("type").asText()).isEqualTo("timestamp");
        assertThat(columns.get(15).path("values").isNull()).isTrue();
        JsonNode code = columns.get(10);
        assertThat(code.path("name").asText()).isEqualTo("codeCode");
        assertThat(code.path("values")).hasSize(184);
        assertThat(objectMapper.convertValue(code.path("values"), List.class)).contains("431856006", "433144002");
        assertThat(objectMapper.convertValue(columns.get(3).path("values"), List.class)).containsExactly("active", "resolved");
        // A column with a value per row has no value list
        assertThat(columns.get(0).path("name").asText()).isEqualTo("id");
        assertThat(columns.get(0).path("values").isNull()).isTrue();
    }

    @Test
    void searchWithoutTextLeavesMatchedColumnsNull() {
        assertThat(table(search(""), MEDICATIONS).matchedColumns()).isNull();
    }

    @Test
    void searchJsonCarriesTheTableType() throws Exception {
        String body = """
            {"facets": [], "search": "dose", "consents": []}""";
        JsonNode page = json(
            mockMvc.perform(post("/concepts").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString()
        );

        JsonNode medications = find(page.path("content"), MEDICATIONS);
        assertThat(medications.path("type").asText()).isEqualTo("Table");
        assertThat(medications.path("matchedColumns").get(0).asText()).isEqualTo("dose_mg");
        assertThat(medications.has("columns")).isFalse();
    }

    @Test
    void conceptDetailReturnsTheLightForm() {
        Concept concept = conceptService.conceptDetail("phs000007", MEDICATIONS).orElseThrow();

        assertThat(concept).isInstanceOf(TableConcept.class);
        assertThat(concept.meta()).containsEntry("Description", "Prescriptions recorded at each exam");
    }

    @Test
    void tablesAppearInTheTree() {
        Concept root = conceptService.conceptTree("phs000007", "\\phs000007\\", 1).orElseThrow();

        assertThat(root.children()).filteredOn(c -> c.type() == ConceptType.Table).extracting(Concept::conceptPath)
            .containsExactlyInAnyOrder(MEDICATIONS, "\\phs000007\\lab_results\\", DIET);
    }

    @Test
    void legacySearchLeavesTablesOut() {
        int legacy = legacySearchRepository.getLegacySearchResults(new Filter(List.of(), "", List.of()), Pageable.unpaged()).size();
        int concepts = conceptService.listConcepts(new Filter(List.of(), "", List.of()), Pageable.unpaged()).size();

        assertThat(legacy).isEqualTo(concepts - 4);
    }

    @Test
    void tableDetailReturnsEveryColumnInOrder() throws Exception {
        JsonNode table = json(
            mockMvc.perform(post("/tables/detail/phs000007").contentType(MediaType.TEXT_PLAIN).content(MEDICATIONS))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()
        );

        assertThat(table.path("conceptPath").asText()).isEqualTo(MEDICATIONS);
        assertThat(table.path("studyAcronym").asText()).isEqualTo("FHS");
        assertThat(table.path("meta").path("Description").asText()).isEqualTo("Prescriptions recorded at each exam");
        JsonNode columns = table.path("columns");
        assertThat(columns).hasSize(3);
        assertThat(objectMapper.convertValue(columns.get(0), Map.class)).containsEntry("name", "drug").containsEntry("type", "string")
            .containsEntry("nullable", false).containsEntry("values", List.of("atorvastatin", "insulin", "lisinopril", "metformin"))
            .containsEntry("min", null);
        assertThat(objectMapper.convertValue(columns.get(1), Map.class)).containsEntry("name", "dose_mg").containsEntry("type", "numeric")
            .containsEntry("nullable", true).containsEntry("min", 10.0).containsEntry("max", 1000.0).containsEntry("values", null);
        assertThat(columns.get(2).path("type").asText()).isEqualTo("boolean");
    }

    @Test
    void tableDetailIs404ForAnUnknownPathOrAConceptThatIsNotATable() throws Exception {
        mockMvc.perform(post("/tables/detail/phs000007").contentType(MediaType.TEXT_PLAIN).content("\\phs000007\\nope\\"))
            .andExpect(status().isNotFound());
        mockMvc.perform(
            post("/tables/detail/phs000007").contentType(MediaType.TEXT_PLAIN).content("\\phs000007\\pht000021\\phv00003844\\FL200\\")
        ).andExpect(status().isNotFound());
        mockMvc.perform(post("/tables/detail/phs002715").contentType(MediaType.TEXT_PLAIN).content(MEDICATIONS))
            .andExpect(status().isNotFound());
    }

    private List<Concept> search(String text) {
        return conceptService.listConcepts(new Filter(List.of(), text, List.of()), Pageable.unpaged());
    }

    private List<Concept> searchWithConsents(String text, String... consents) {
        return conceptService.listConcepts(new Filter(List.of(), text, List.of(consents)), Pageable.unpaged());
    }

    private static TableConcept table(List<Concept> concepts, String path) {
        return concepts.stream().filter(c -> c.conceptPath().equals(path)).map(TableConcept.class::cast).findFirst()
            .orElseThrow(() -> new AssertionError(path + " not in " + concepts.stream().map(Concept::conceptPath).toList()));
    }

    private JsonNode json(String body) throws Exception {
        return objectMapper.readTree(body);
    }

    private static JsonNode find(JsonNode concepts, String path) {
        List<String> paths = new ArrayList<>();
        for (JsonNode concept : concepts) {
            if (concept.path("conceptPath").asText().equals(path)) {
                return concept;
            }
            paths.add(concept.path("conceptPath").asText());
        }
        throw new AssertionError(path + " not in " + paths);
    }
}
