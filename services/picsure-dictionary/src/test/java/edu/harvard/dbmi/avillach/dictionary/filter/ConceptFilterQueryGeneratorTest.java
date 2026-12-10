package edu.harvard.dbmi.avillach.dictionary.filter;

import edu.harvard.dbmi.avillach.dictionary.concept.ConceptFilterQueryGenerator;
import edu.harvard.dbmi.avillach.dictionary.facet.Facet;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Testcontainers
@SpringBootTest
class ConceptFilterQueryGeneratorTest {

    @Container
    static final PostgreSQLContainer<?> databaseContainer = new PostgreSQLContainer<>("postgres:16").withReuse(true)
        .withCopyFileToContainer(MountableFile.forClasspathResource("seed.sql"), "/docker-entrypoint-initdb.d/seed.sql");

    @DynamicPropertySource
    static void mySQLProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", databaseContainer::getJdbcUrl);
        registry.add("spring.datasource.username", databaseContainer::getUsername);
        registry.add("spring.datasource.password", databaseContainer::getPassword);
        registry.add("spring.datasource.db", databaseContainer::getDatabaseName);
    }

    @Autowired
    ConceptFilterQueryGenerator subject;

    @Autowired
    NamedParameterJdbcTemplate template;

    @Test
    void shouldSortValueMatchesAboveSearchMatches() {
        Filter filter = new Filter(List.of(), "origin", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertEquals(List.of(271, 270), actual);
    }

    @Test
    void shouldFindValuesNotInSearchString() {
        Filter filter = new Filter(List.of(), "gremlin", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertEquals(List.of(271), actual);
    }

    @Test
    void shouldPutStigvarsLastForEmptySearch() {
        Filter filter = new Filter(List.of(), "", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertEquals(246, actual.getLast());
    }

    @Test
    void shouldGenerateForHarmonizedConsents() {
        Filter filter = new Filter(List.of(), "", List.of("phs001963.c1"));
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(270, 271);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldHandleMultiWordSearch() {
        Filter filter = new Filter(List.of(), "respiratory diseases", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertFalse(actual.isEmpty(), "Multi-word search should return results");
    }

    @Test
    void shouldHandleSingleWordSearch() {
        Filter filter = new Filter(List.of(), "asthma", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertFalse(actual.isEmpty(), "Single-word search should return results");
    }

    @Test
    void shouldReturnUnionForOrSearch() {
        List<Integer> origin = conceptIds("origin");
        List<Integer> respiratory = conceptIds("respiratory diseases");

        List<Integer> actual = conceptIds("origin|respiratory diseases");

        Set<Integer> union = new HashSet<>(origin);
        union.addAll(respiratory);

        Assertions.assertFalse(origin.isEmpty());
        Assertions.assertFalse(respiratory.isEmpty());
        Assertions.assertEquals(union, new HashSet<>(actual));
        Assertions.assertEquals(union.size(), actual.size(), "OR search should not repeat a concept");
    }

    @Test
    void shouldReturnOtherTermsWhenOneOrTermHasNoMatch() {
        Assertions.assertEquals(conceptIds("gremlin"), conceptIds("gremlin|zzznotaword"));
    }

    private List<Integer> conceptIds(String search) {
        QueryParamPair pair = subject.generateFilterQuery(new Filter(List.of(), search, List.of()), Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";
        return template.queryForList(query, pair.params(), Integer.class);
    }

    @Test
    void shouldHandleSearchWithExtraSpaces() {
        Filter filter = new Filter(List.of(), "  respiratory   diseases  ", List.of());
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);

        Assertions.assertFalse(actual.isEmpty(), "Search with extra spaces should return results");
    }

    @Test
    void shouldGenerateForFacetAndSearchNoMatch() {
        Filter f =
            new Filter(List.of(new Facet("phs000007", "FHS", "", "", null, null, "study_ids_dataset_ids", null)), "smoke", List.of());
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of();

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForFHSFacet() {
        Filter f = new Filter(List.of(new Facet("phs000007", "FHS", "", "", null, null, "study_ids_dataset_ids", null)), "", List.of());
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(229, 232, 235);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForFHSFacetWithConsent1() {
        Filter f = new Filter(
            List.of(new Facet("phs000007", "FHS", "", "", null, null, "study_ids_dataset_ids", null)), "", List.of("phs000007.c1")
        );
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(229, 232, 235);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForFHSFacetWithConsent1And2() {
        Filter f = new Filter(
            List.of(new Facet("phs000007", "FHS", "", "", null, null, "study_ids_dataset_ids", null)), "",
            List.of("phs000007.c1", "phs000007.c2")
        );
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(229, 232, 235);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForFHSFacetWithConsent3() {
        Filter f =
            new Filter(List.of(new Facet("phs000007", "FHS", "", "", null, null, "study_ids_dataset_ids", null)), "", List.of("dne.c3"));
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of();

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForFacetAndSearchMatch() {
        Filter f =
            new Filter(List.of(new Facet("phs002715", "NSRR", "", "", null, null, "study_ids_dataset_ids", null)), "smoke", List.of());
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(249);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldGenerateForNSRRFacet() {
        Filter f = new Filter(List.of(new Facet("phs002715", "NSRR", "", "", null, null, "study_ids_dataset_ids", null)), "", List.of());
        QueryParamPair pair = subject.generateFilterQuery(f, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";

        List<Integer> actual = template.queryForList(query, pair.params(), Integer.class);
        List<Integer> expected = List.of(248, 249);

        Assertions.assertEquals(expected, actual);
    }

    @Test
    void shouldAndFacetCategoriesTogether() {
        List<Facet> harmonized = List.of(new Facet("PhenX", "nsrr_harmonized"), new Facet("taps_tool", "nsrr_harmonized"));
        Filter harmonizedOnly = new Filter(harmonized, "", List.of());
        Filter both = new Filter(
            List.of(
                new Facet("phs000007", "study_ids_dataset_ids"), new Facet("phs002715", "study_ids_dataset_ids"), harmonized.get(0),
                harmonized.get(1)
            ), "", List.of()
        );

        Assertions.assertEquals(List.of(229, 271), conceptIds(harmonizedOnly));
        Assertions.assertEquals(List.of(229), conceptIds(both));
        Assertions.assertEquals(1L, count(both));
    }

    @Test
    void shouldKeepFacetCategoryOutOfQueryText() {
        String category = "study ids and dataset ids";
        Filter f = new Filter(List.of(new Facet("phs000007", category), new Facet("PhenX", "nsrr_harmonized")), "", List.of());

        QueryParamPair filterPair = subject.generateFilterQuery(f, Pageable.unpaged());
        QueryParamPair countPair = subject.generateCountQuery(f);

        Assertions.assertFalse(filterPair.query().contains(category));
        Assertions.assertFalse(countPair.query().contains(category));
        Assertions.assertTrue(filterPair.params().getValues().containsValue(category));
        Assertions.assertTrue(countPair.params().getValues().containsValue(category));
        // No category has that name, so nothing matches.
        Assertions.assertEquals(List.of(), conceptIds(f));
        Assertions.assertEquals(0L, count(f));
    }

    private List<Integer> conceptIds(Filter filter) {
        QueryParamPair pair = subject.generateFilterQuery(filter, Pageable.unpaged());
        String query = "WITH " + pair.query() + "\n SELECT concept_node_id FROM concepts_filtered_sorted;";
        return template.queryForList(query, pair.params(), Integer.class);
    }

    private long count(Filter filter) {
        QueryParamPair pair = subject.generateCountQuery(filter);
        return template.queryForObject(pair.query(), pair.params(), Long.class);
    }
}
