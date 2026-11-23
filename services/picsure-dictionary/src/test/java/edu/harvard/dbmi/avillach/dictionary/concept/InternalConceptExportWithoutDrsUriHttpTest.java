package edu.harvard.dbmi.avillach.dictionary.concept;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import edu.harvard.hms.dbmi.avillach.commons.security.InternalTokenFilter;

/**
 * Full-context coverage of {@code POST /internal/concepts/export-metadata} over the seeded PostgreSQL container for a deployment whose
 * {@code metadata.internal_export_keys} is blank, so it exports no metadata key at all. A request for {@code drs_uri} is still answered 200
 * with the concept's display, dataset and description. The stored {@code drs_uri} value is not returned, and the response names
 * {@code drs_uri} as unserved.
 */
@Testcontainers
@SpringBootTest(
    properties = {"picsure.internal.token=" + InternalConceptExportWithoutDrsUriHttpTest.TOKEN, "metadata.internal_export_keys="}
)
@AutoConfigureMockMvc
class InternalConceptExportWithoutDrsUriHttpTest {

    static final String TOKEN = "inbound-secret";

    private static final String EXPORT_URL = "/internal/concepts/export-metadata";
    private static final String COLA_PATH = "\\phs000007\\pht000021\\phv00003844\\FL200\\";
    private static final int DRS_URI_ROW_ID = 900_002;
    private static final String DRS_URI_JSON = "[\"drs://dg.4503:dg.4503/aaa\"]";
    private static final String EXPORT_BODY =
        "{\"conceptPaths\":[\"\\\\phs000007\\\\pht000021\\\\phv00003844\\\\FL200\\\\\"],\"metaKeys\":[\"drs_uri\"]}";

    @Container
    static final PostgreSQLContainer<?> databaseContainer = new PostgreSQLContainer<>("postgres:16").withReuse(true)
        .withCopyFileToContainer(MountableFile.forClasspathResource("seed.sql"), "/docker-entrypoint-initdb.d/seed.sql");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", databaseContainer::getJdbcUrl);
        registry.add("spring.datasource.username", databaseContainer::getUsername);
        registry.add("spring.datasource.password", databaseContainer::getPassword);
        registry.add("spring.datasource.db", databaseContainer::getDatabaseName);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void addDrsUriRow() {
        jdbcTemplate.update(
            "INSERT INTO concept_node_meta (concept_node_meta_id, concept_node_id, key, value) OVERRIDING SYSTEM VALUE "
                + "SELECT ?, concept_node_id, 'drs_uri', ? FROM concept_node WHERE concept_path = ?",
            DRS_URI_ROW_ID, DRS_URI_JSON, COLA_PATH
        );
    }

    @AfterEach
    void removeDrsUriRow() {
        jdbcTemplate.update("DELETE FROM concept_node_meta WHERE concept_node_meta_id = ?", DRS_URI_ROW_ID);
    }

    @Test
    void aRequestForDrsUriIsServedWithoutItAndNamesItUnserved() throws Exception {
        String body = mockMvc
            .perform(
                post(EXPORT_URL).header(InternalTokenFilter.HEADER, TOKEN).contentType(MediaType.APPLICATION_JSON).content(EXPORT_BODY)
            ).andExpect(status().isOk()).andExpect(jsonPath("$.concepts.length()").value(1))
            .andExpect(jsonPath("$.concepts[0].conceptPath").value(COLA_PATH)).andExpect(jsonPath("$.concepts[0].display").isNotEmpty())
            .andExpect(jsonPath("$.concepts[0].dataset").value("phs000007")).andExpect(jsonPath("$.concepts[0].description").isNotEmpty())
            .andExpect(jsonPath("$.concepts[0].meta.length()").value(0)).andExpect(jsonPath("$.unservedMetaKeys.length()").value(1))
            .andExpect(jsonPath("$.unservedMetaKeys[0]").value("drs_uri")).andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("drs://");
    }
}
