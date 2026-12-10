package edu.harvard.dbmi.avillach.dictionary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.dbmi.avillach.dictionary.filter.Filter;
import edu.harvard.hms.dbmi.avillach.openapi.OpenApiConfiguration;
import edu.harvard.hms.dbmi.avillach.openapi.OpenApiDocumentAssertions;

/**
 * The live document is served unauthenticated, names this service, carries the bearer scheme, and covers every visible handler with a
 * summarised operation. An endpoint cannot vanish from the document, and the annotation pass cannot skip one, without failing here. Each
 * handler's request and response schema is pinned too, with the fields the frontend and the Python adapter read and the bare-array shapes
 * they depend on.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiDocumentTest {

    private static final String SCHEMA_PREFIX = "#/components/schemas/";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void documentCoversEveryVisibleHandler() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andReturn().getResponse().getContentAsString();
        JsonNode document = objectMapper.readTree(body);

        assertThat(document.path("info").path("title").asText()).isEqualTo("Dictionary");
        assertThat(document.path("info").path("version").asText()).isNotBlank();
        assertThat(document.path("components").path("securitySchemes").has(OpenApiConfiguration.BEARER_SCHEME)).isTrue();
        assertThat(document.path("security").get(0).has(OpenApiConfiguration.BEARER_SCHEME)).isTrue();
        OpenApiDocumentAssertions.assertCovers(document, handlerMapping);
    }

    @Test
    void conceptSearchAndDumpReturnTheConceptPage() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/concepts", "Filter");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/concepts", "200", "ConceptPage");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/concepts/dump", "200", "ConceptPage");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "ConceptPage", "content", "pageable", "totalElements", "totalPages", "last", "numberOfElements", "sort", "first",
            "size", "number", "empty"
        );
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "ConceptPageable", "pageNumber", "pageSize", "sort", "offset", "paged", "unpaged");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ConceptSort", "unsorted", "sorted", "empty");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "ConceptPage", "ConceptPageable", "ConceptSort");
        assertThat(document.path("components").path("schemas").has("PageConcept")).isFalse();
    }

    @Test
    void conceptIsOneOfThreeShapesDiscriminatedByType() throws Exception {
        JsonNode document = document();
        JsonNode concept = schema(document, "Concept");

        assertThat(concept.path("description").asText()).isNotBlank();
        assertThat(concept.has("oneOf")).isFalse();
        assertThat(concept.path("discriminator").path("propertyName").asText()).isEqualTo("type");
        assertThat(concept.path("discriminator").path("mapping").path("Categorical").asText())
            .isEqualTo(SCHEMA_PREFIX + "CategoricalConcept");
        assertThat(concept.path("discriminator").path("mapping").path("Continuous").asText())
            .isEqualTo(SCHEMA_PREFIX + "ContinuousConcept");
        assertThat(concept.path("discriminator").path("mapping").path("Table").asText()).isEqualTo(SCHEMA_PREFIX + "TableConcept");
        for (String subtype : List.of("CategoricalConcept", "ContinuousConcept", "TableConcept")) {
            assertThat(schema(document, subtype).path("allOf").path(0).path("$ref").asText()).isEqualTo(SCHEMA_PREFIX + "Concept");
            JsonNode type = properties(document, subtype).path("type");
            assertThat(enumValues(type)).containsExactly("Categorical", "Continuous", "Table");
            assertThat(type.path("x-enum-descriptions")).hasSize(3);
            OpenApiDocumentAssertions.assertSchemaHasFields(
                document, subtype, "conceptPath", "name", "display", "dataset", "description", "allowFiltering", "studyAcronym", "meta",
                "children", "table", "study", "type"
            );
        }
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "CategoricalConcept", "values");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ContinuousConcept", "min", "max");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "TableConcept", "matchedColumns");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "Dataset", "ref", "fullName", "abbreviation", "description", "meta");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "CategoricalConcept", "ContinuousConcept", "TableConcept", "Dataset");

        assertIsAnyConcept(responseSchema(document, "post", "/concepts/detail/{dataset}"));
        assertIsAnyConcept(responseSchema(document, "post", "/concepts/tree/{dataset}"));
        assertIsBareArrayOfAnyConcept(responseSchema(document, "post", "/concepts/detail"));
        assertIsBareArrayOfAnyConcept(responseSchema(document, "post", "/concepts/hierarchy/{dataset}"));
        assertIsBareArrayOfAnyConcept(responseSchema(document, "get", "/concepts/tree"));
        assertIsBareArrayOfAnyConcept(schema(document, "ConceptPage").path("properties").path("content"));
        assertIsBareArrayOfAnyConcept(properties(document, "CategoricalConcept").path("children"));
        assertIsAnyConcept(properties(document, "ContinuousConcept").path("table"));
    }

    @Test
    void tableDetailReturnsTheTableWithItsColumns() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/tables/detail/{dataset}", "200", "TableDetail");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "TableDetail", "conceptPath", "name", "display", "dataset", "description", "studyAcronym", "allowFiltering", "meta",
            "columns"
        );
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "TableColumn", "name", "display", "description", "type", "nullable", "values", "min", "max");
        assertThat(enumValues(properties(document, "TableColumn").path("type")))
            .containsExactly("string", "numeric", "boolean", "timestamp");
    }

    @Test
    void conceptPathBodiesAreRawStrings() throws Exception {
        JsonNode document = document();

        for (String path : List.of("/concepts/detail/{dataset}", "/concepts/tree/{dataset}", "/concepts/hierarchy/{dataset}")) {
            JsonNode content = document.path("paths").path(path).path("post").path("requestBody").path("content");
            assertThat(content.has("text/plain")).as("%s text/plain body", path).isTrue();
            for (JsonNode body : List.of(requestSchema(document, "post", path), content.path("text/plain").path("schema"))) {
                assertThat(body.path("type").asText()).as(path).isEqualTo("string");
                assertThat(body.path("description").asText()).as(path).contains("raw string body");
                assertThat(body.path("example").asText()).as(path).startsWith("\\Synthea\\");
            }
        }
        JsonNode bulk = requestSchema(document, "post", "/concepts/detail");
        assertThat(bulk.path("type").asText()).isEqualTo("array");
        assertThat(bulk.path("items").path("type").asText()).isEqualTo("string");
        assertThat(bulk.path("description").asText()).isNotBlank();
        assertThat(bulk.path("example")).hasSize(2);
    }

    @Test
    void everyVisibleOperationExplainsHowToCallIt() throws Exception {
        JsonNode document = document();

        document.path("paths").properties().forEach(path -> path.getValue().properties().forEach(operation -> {
            assertThat(operation.getValue().path("description").asText()).as("%s %s", operation.getKey(), path.getKey()).contains("curl");
        }));
        assertThat(document.path("paths").path("/concepts").path("post").path("description").asText())
            .contains("page_number", "`last`", "`consents`");
    }

    @Test
    void everyFilterExampleIsAFilter() throws Exception {
        JsonNode document = document();

        for (String path : List.of("/concepts", "/facets")) {
            JsonNode examples = document.path("paths").path(path).path("post").path("requestBody").path("content").path("application/json")
                .path("examples");
            assertThat(examples.size()).as("%s examples", path).isGreaterThan(2);
            examples.forEach(example -> objectMapper.convertValue(example.path("value"), Filter.class));
        }
    }

    @Test
    void facetsAreDocumented() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/facets", "Filter");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/facets", "200", "FacetCategory");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/facets/{facetCategory}/{facet}", "200", "Facet");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "Filter", "facets", "search", "consents");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "FacetCategory", "name", "display", "description", "facets");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "Facet", "name", "display", "description", "fullName", "count", "children", "category", "meta"
        );
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "Filter", "Facet", "FacetCategory");
    }

    @Test
    void dashboardAndDrawerAreHidden() throws Exception {
        JsonNode document = document();

        List<String> paths = new ArrayList<>();
        document.path("paths").fieldNames().forEachRemaining(paths::add);
        assertThat(paths).noneMatch(path -> path.startsWith("/dashboard"));
        List<String> tags = new ArrayList<>();
        document.path("tags").forEach(tag -> tags.add(tag.path("name").asText()));
        assertThat(tags).doesNotContain("Dashboard", "Dashboard drawer");
    }

    @Test
    void legacySearchBindsATypedRequest() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/search", "LegacySearchQuery");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/search", "200", "LegacyResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "LegacySearchQuery", "query");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "LegacySearchCriteria", "searchTerm", "limit");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "LegacySearchQuery", "LegacySearchCriteria");
        assertThat(document.path("paths").path("/search").path("post").path("responses").has("400")).isTrue();
    }

    @Test
    void everySchemaInTheDocumentIsDocumented() throws Exception {
        JsonNode document = document();
        List<String> names = new ArrayList<>();
        document.path("components").path("schemas").fieldNames().forEachRemaining(names::add);

        assertThat(names).containsExactlyInAnyOrder(
            "CategoricalConcept", "CategoricalMetadata", "Concept", "ConceptPage", "ConceptPageable", "ConceptSort", "ContinuousConcept",
            "ContinuousMetadata", "Dataset", "Facet", "FacetCategory", "Filter", "LegacyResponse", "LegacySearchCriteria",
            "LegacySearchQuery", "Metadata", "Result", "Results", "SearchResult", "TableColumn", "TableConcept", "TableDetail"
        );
        assertThat(schema(document, "Metadata").path("description").asText()).isNotBlank();
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "LegacyResponse", "results");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "Results", "searchResults");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "SearchResult", "result");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "Result", "metadata", "values", "studyId", "dtId", "varId", "is_categorical", "is_continuous");
        assertThat(properties(document, "CategoricalMetadata")).hasSize(27);
        assertThat(properties(document, "ContinuousMetadata")).hasSize(29);
        names.removeAll(List.of("Concept", "Metadata", "CategoricalMetadata", "ContinuousMetadata"));
        OpenApiDocumentAssertions.assertSchemaDocumented(document, names.toArray(String[]::new));
        assertThatThrownBy(() -> OpenApiDocumentAssertions.assertSchemaDocumented(document, "CategoricalMetadata", "ContinuousMetadata"))
            .isInstanceOf(AssertionError.class).hasMessage(
                "schemas do not meet the @Schema convention:\n  CategoricalMetadata.columnmeta_min has no example\n"
                    + "  CategoricalMetadata.data_hierarchy has no example\n  CategoricalMetadata.columnmeta_max has no example\n"
                    + "  ContinuousMetadata.data_hierarchy has no example"
            );
    }

    private JsonNode document() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    private static JsonNode schema(JsonNode document, String schemaName) {
        JsonNode schema = document.path("components").path("schemas").path(schemaName);
        assertThat(schema.isObject()).as("schema %s", schemaName).isTrue();
        return schema;
    }

    private static JsonNode properties(JsonNode document, String schemaName) {
        JsonNode schema = schema(document, schemaName);
        return schema.has("allOf") ? schema.path("allOf").path(1).path("properties") : schema.path("properties");
    }

    private static JsonNode requestSchema(JsonNode document, String method, String path) {
        JsonNode schema =
            document.path("paths").path(path).path(method).path("requestBody").path("content").path("application/json").path("schema");
        assertThat(schema.isObject()).as("request schema of %s %s", method, path).isTrue();
        return schema;
    }

    private static JsonNode responseSchema(JsonNode document, String method, String path) {
        JsonNode content = document.path("paths").path(path).path(method).path("responses").path("200").path("content");
        assertThat(content).as("response media types of %s %s", method, path).hasSize(1);
        return content.elements().next().path("schema");
    }

    private static List<String> enumValues(JsonNode property) {
        List<String> values = new ArrayList<>();
        property.path("enum").forEach(value -> values.add(value.asText()));
        return values;
    }

    private static void assertIsAnyConcept(JsonNode schema) {
        List<String> refs = new ArrayList<>();
        schema.path("oneOf").forEach(option -> refs.add(option.path("$ref").asText()));
        assertThat(refs)
            .containsExactly(SCHEMA_PREFIX + "CategoricalConcept", SCHEMA_PREFIX + "ContinuousConcept", SCHEMA_PREFIX + "TableConcept");
    }

    private static void assertIsBareArrayOfAnyConcept(JsonNode schema) {
        JsonNode type = schema.path("type");
        assertThat(type.isArray() ? type.path(0).asText() : type.asText()).isEqualTo("array");
        assertIsAnyConcept(schema.path("items"));
    }
}
