package edu.harvard.hms.dbmi.avillach.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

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

import edu.harvard.hms.dbmi.avillach.openapi.OpenApiConfiguration;
import edu.harvard.hms.dbmi.avillach.openapi.OpenApiDocumentAssertions;

/**
 * The live document is served unauthenticated, names this service, carries the bearer scheme, and covers every visible handler with a
 * summarised operation. An endpoint cannot vanish from the document, and the annotation pass cannot skip one, without failing here. This is
 * also PSAMA's first test to boot the full application context: an in-memory H2 schema stands in for MySQL, and {@code NON_KEYWORDS}
 * excuses the columns Hibernate would otherwise refuse because H2 reserves their names. Required authorities appear in a description only
 * as the sentence the shared customizer writes from {@code @PreAuthorize}, never as hand-written prose, and a handler marked
 * {@code @PublicEndpoint} gets the sentence for its level. The cache inspection controller is switched on so its operations are covered
 * too.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {"spring.datasource.url=jdbc:h2:mem:psama-openapi;MODE=MySQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER,VALUE,KEY",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "APPLICATION_CLIENT_SECRET=openapi-test-placeholder-secret", "management.endpoints.web.exposure.include=none",
        "app.cache.inspect.enabled=true"}
)
@AutoConfigureMockMvc
class OpenApiDocumentTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void identityCheckDocumentsAnonymousAccessAndItsRequestAndVerdict() throws Exception {
        JsonNode document = document();
        JsonNode operation = document.path("paths").path("/token/identity").path("post");
        assertThat(operation.path("description").asText()).endsWith("Public, no token needed.");
        assertThat(operation.path("security").isArray()).isTrue();
        assertThat(operation.path("security")).isEmpty();
        assertThat(
            operation.path("requestBody").path("content").path(MediaType.APPLICATION_JSON_VALUE).path("schema").path("$ref").asText()
        ).isEqualTo("#/components/schemas/TokenIdentityRequest");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/token/identity", "200", "TokenIdentityResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/token/identity", "400", "TokenIdentityResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "TokenIdentityResponse", "verified", "expired", "sub");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "TokenIdentityRequest", "TokenIdentityResponse");
    }

    @Test
    void documentCoversEveryVisibleHandler() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andReturn().getResponse().getContentAsString();
        JsonNode document = objectMapper.readTree(body);

        assertThat(document.path("info").path("title").asText()).isEqualTo("PIC-SURE Auth Micro-Application (PSAMA)");
        assertThat(document.path("info").path("version").asText()).isNotBlank();
        assertThat(document.path("components").path("securitySchemes").has(OpenApiConfiguration.BEARER_SCHEME)).isTrue();
        assertThat(document.path("security").get(0).has(OpenApiConfiguration.BEARER_SCHEME)).isTrue();
        assertThat(document.path("paths").has("/swagger.json")).isFalse();
        assertThat(document.path("paths").has("/swagger.yaml")).isFalse();
        OpenApiDocumentAssertions.assertCovers(document, handlerMapping);
    }

    @Test
    void requiredAuthoritiesComeFromTheGuards() throws Exception {
        JsonNode paths =
            objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString()).path("paths");

        assertThat(description(paths, "/user", "get")).isEqualTo("Lists every user.\n\nRequired authorities: ADMIN, SUPER_ADMIN.");
        assertThat(description(paths, "/accessRule", "post"))
            .isEqualTo("Creates the access rules in the request body.\n\nRequired authorities: SUPER_ADMIN.");
        assertThat(description(paths, "/user", "post")).isEqualTo("Creates the users in the request body.\n\nRequired authorities: ADMIN.");
        assertThat(description(paths, "/user/me", "get"))
            .isEqualTo("Returns the caller's profile, including the long-term token.\n\nAny authenticated user.");
        assertThat(description(paths, "/tos/latest", "get")).endsWith("\n\nPublic, no token needed.");
        assertThat(description(paths, "/application", "get"))
            .isEqualTo("Lists every registered application.\n\nRequired authorities: ADMIN, SUPER_ADMIN.");
        paths.forEach(
            path -> path.forEach(
                operation -> assertThat(operation.path("description").asText()).doesNotContainIgnoringCase("requires")
                    .doesNotContainIgnoringCase("role restrictions")
            )
        );
    }

    @Test
    void adminWritesDocumentTheirRequestRecords() throws Exception {
        JsonNode document = objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString());
        Map<String, String> records = Map.ofEntries(
            Map.entry("/user post", "UserCreateRequest"), Map.entry("/user patch", "UserUpdateRequest"),
            Map.entry("/role post", "RoleCreateRequest"), Map.entry("/role patch", "RoleUpdateRequest"),
            Map.entry("/privilege post", "PrivilegeCreateRequest"), Map.entry("/privilege patch", "PrivilegeUpdateRequest"),
            Map.entry("/connection post", "ConnectionCreateRequest"), Map.entry("/connection patch", "ConnectionUpdateRequest"),
            Map.entry("/mapping post", "UserMetadataMappingCreateRequest"), Map.entry("/mapping patch", "UserMetadataMappingUpdateRequest"),
            Map.entry("/accessRule post", "AccessRuleCreateRequest"), Map.entry("/accessRule patch", "AccessRuleUpdateRequest"),
            Map.entry("/application post", "ApplicationCreateRequest"), Map.entry("/application patch", "ApplicationUpdateRequest")
        );

        records.forEach((operation, record) -> {
            String[] pathAndMethod = operation.split(" ");
            JsonNode body = document.path("paths").path(pathAndMethod[0]).path(pathAndMethod[1]).path("requestBody").path("content")
                .path(MediaType.APPLICATION_JSON_VALUE).path("schema");
            assertThat(body.path("items").path("$ref").asText()).as(operation).isEqualTo("#/components/schemas/" + record);
            assertThat(document.path("paths").path(pathAndMethod[0]).has("put")).as("%s must not also answer PUT", pathAndMethod[0])
                .isFalse();
        });
        JsonNode userUpdate = document.path("components").path("schemas").path("UserUpdateRequest").path("properties");
        assertThat(userUpdate.has("email")).isTrue();
        List<String> loginOwned = List.of("subject", "token", "passport", "acceptedTOS", "matched", "auth0metadata");
        loginOwned.forEach(field -> assertThat(userUpdate.has(field)).as("UserUpdateRequest must not document %s", field).isFalse());
    }

    @Test
    void applicationEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/application/{applicationId}", "200", "ApplicationResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/application", "200", "ApplicationResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/application", "200", "ApplicationResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/application", "200", "ApplicationResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "delete", "/application/{applicationId}", "200", "ApplicationResponse");
        OpenApiDocumentAssertions
            .assertResponseSchema(document, "get", "/application/refreshToken/{applicationId}", "200", "ApplicationTokenResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ApplicationResponse", "uuid", "name");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ApplicationTokenResponse", "token");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "ApplicationResponse", "ApplicationTokenResponse");
        assertThat(document.path("components").path("schemas").path("ApplicationResponse").path("properties").has("token")).isFalse();
    }

    @Test
    void connectionEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/connection/{connectionId}", "200", "ConnectionResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/connection", "200", "ConnectionResponse");
        OpenApiDocumentAssertions.assertEnvelope(document, "post", "/connection", "200", "ConnectionResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/connection", "200", "ConnectionResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "delete", "/connection/{connectionId}", "200", "ConnectionResponse");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "ConnectionResponse", "uuid", "id", "label", "subPrefix", "requiredFields");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "ConnectionResponse", "PicSureResponseBodyListConnectionResponse");
        JsonNode requiredFields =
            document.path("components").path("schemas").path("ConnectionResponse").path("properties").path("requiredFields");
        assertThat(requiredFields.path("type").asText()).isEqualTo("string");
    }

    @Test
    void mappingEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/mapping/{connectionId}", "200", "ConnectionResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/mapping", "200", "UserMetadataMappingResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/mapping", "200", "UserMetadataMappingResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/mapping", "200", "UserMetadataMappingResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "delete", "/mapping/{mappingId}", "200", "UserMetadataMappingResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "UserMetadataMappingResponse", "uuid", "connection", "generalMetadataJsonPath", "auth0MetadataJsonPath"
        );
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "UserMetadataMappingResponse");
    }

    @Test
    void accessRuleEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/accessRule/{accessRuleId}", "200", "AccessRuleResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/accessRule", "200", "AccessRuleResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/accessRule", "200", "AccessRuleResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/accessRule", "200", "AccessRuleResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "delete", "/accessRule/{accessRuleId}", "200", "AccessRuleResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/accessRule/allTypes", "200", "AccessRuleTypesResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "AccessRuleResponse", "uuid", "name", "description", "type", "rule", "value", "gates", "gateAnyRelation",
            "evaluateOnlyByGates", "subAccessRule", "checkMapNode", "checkMapKeyOnly"
        );
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "AccessRuleTypesResponse", "types");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "AccessRuleResponse", "AccessRuleTypesResponse");
        JsonNode accessRule = document.path("components").path("schemas").path("AccessRuleResponse").path("properties");
        assertThat(accessRule.has("mergedValues")).isFalse();
        assertThat(accessRule.has("mergedName")).isFalse();
    }

    @Test
    void privilegeEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/privilege/{privilegeId}", "200", "PrivilegeResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/privilege", "200", "PrivilegeResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/privilege", "200", "PrivilegeResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/privilege", "200", "PrivilegeResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "delete", "/privilege/{privilegeId}", "200", "PrivilegeResponse");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "PrivilegeResponse", "uuid", "name", "description", "application", "accessRules");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ApplicationResponse", "uuid", "name");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "PrivilegeResponse", "ApplicationResponse");
        JsonNode privilege = document.path("components").path("schemas").path("PrivilegeResponse").path("properties");
        assertThat(privilege.path("application").path("$ref").asText()).isEqualTo("#/components/schemas/ApplicationResponse");
        assertThat(privilege.path("accessRules").path("items").path("$ref").asText()).isEqualTo("#/components/schemas/AccessRuleResponse");
        assertThat(document.path("components").path("schemas").path("ApplicationResponse").path("properties").has("token")).isFalse();
    }

    @Test
    void roleEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/role/{roleId}", "200", "RoleResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/role", "200", "RoleResponse");
        OpenApiDocumentAssertions.assertEnvelope(document, "post", "/role", "200", "RoleResponse");
        OpenApiDocumentAssertions.assertEnvelope(document, "patch", "/role", "200", "RoleResponse");
        OpenApiDocumentAssertions.assertEnvelope(document, "delete", "/role/{roleId}", "200", "RoleResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "RoleResponse", "uuid", "name", "description", "privileges");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "PrivilegeResponse", "uuid");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "RoleResponse", "PicSureResponseBodyListRoleResponse");
        JsonNode privileges = document.path("components").path("schemas").path("RoleResponse").path("properties").path("privileges");
        assertThat(privileges.path("items").path("$ref").asText()).isEqualTo("#/components/schemas/PrivilegeResponse");
    }

    @Test
    void adminUserEndpointsDocumentTheirFrozenShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/user/{userId}", "200", "UserResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "get", "/user", "200", "UserResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "post", "/user", "200", "UserResponse");
        OpenApiDocumentAssertions.assertBareArrayOf(document, "patch", "/user", "200", "UserResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "UserResponse", "uuid", "email", "connection", "roles");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ConnectionResponse", "uuid");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "RoleResponse", "uuid");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "UserResponse");
        JsonNode user = document.path("components").path("schemas").path("UserResponse").path("properties");
        List.of("token", "passport", "auth0metadata")
            .forEach(secret -> assertThat(user.has(secret)).as("UserResponse must not document %s", secret).isFalse());
        assertThat(user.path("connection").path("$ref").asText()).isEqualTo("#/components/schemas/ConnectionResponse");
        assertThat(user.path("roles").path("items").path("$ref").asText()).isEqualTo("#/components/schemas/RoleResponse");
        assertThat(user.path("acceptedTOS").path("type").asText()).isEqualTo("integer");
        assertThat(user.path("generalMetadata").path("type").asText()).isEqualTo("string");
    }

    @Test
    void noAdminEndpointDocumentsAnEntity() throws Exception {
        JsonNode schemas = document().path("components").path("schemas");

        List.of(
            "User", "Role", "Privilege", "AccessRule", "Application", "ApplicationForDisplay", "Connection", "UserMetadataMapping",
            "UserConsents", "TermsOfService", "ApiKey"
        ).forEach(entity -> assertThat(schemas.has(entity)).as("the document must not describe the %s entity", entity).isFalse());
    }

    @Test
    void cacheEndpointsDocumentTheirShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertBareArrayOfScalar(document, "get", "/cache", "200", "string");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/cache/{cacheName}", "200", "CacheContentsResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "CacheContentsResponse", "name", "entries");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "CacheContentsResponse");
    }

    @Test
    void adminRequestRecordsAreDocumented() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertSchemaDocumented(
            document, "EntityIdRef", "ConnectionRef", "AccessRuleCreateRequest", "AccessRuleUpdateRequest", "ApplicationCreateRequest",
            "ApplicationUpdateRequest", "ConnectionCreateRequest", "ConnectionUpdateRequest", "PrivilegeCreateRequest",
            "PrivilegeUpdateRequest", "RoleCreateRequest", "RoleUpdateRequest", "UserCreateRequest", "UserUpdateRequest",
            "UserMetadataMappingCreateRequest", "UserMetadataMappingUpdateRequest"
        );
    }

    @Test
    void authenticationDocumentsTheLoginShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/authentication/{idpProvider}", "AuthenticationRequest");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/authentication/{idpProvider}", "200", "AuthenticationResponse");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "AuthenticationRequest", "code", "access_token", "redirectURI", "persona");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "AuthenticationResponse", "oktaIdToken", "token", "acceptedTOS", "userId", "email");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "AuthenticationRequest", "AuthenticationResponse");
        JsonNode acceptedTOS =
            document.path("components").path("schemas").path("AuthenticationResponse").path("properties").path("acceptedTOS");
        assertThat(acceptedTOS.path("type").asText()).as("acceptedTOS stays a string on this endpoint").isEqualTo("string");
    }

    @Test
    void tokenEndpointsDocumentTheGatewayShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/token/inspect", "TokenInspectionRequest");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/token/inspect", "200", "TokenInspectionResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/token/refresh", "200", "RefreshedTokenResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "RefreshedTokenResponse", "token", "expirationDate");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "TokenInspectionRequest", "token", "request");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "TokenInspectionResponse", "active", "uuid", "sub", "email", "roles", "privileges", "tokenRefreshed", "token",
            "message"
        );
        OpenApiDocumentAssertions
            .assertSchemaDocumented(document, "TokenInspectionRequest", "TokenInspectionResponse", "RefreshedTokenResponse");
        JsonNode inspection = document.path("components").path("schemas").path("TokenInspectionResponse").path("properties");
        assertThat(inspection.has("claims")).as("the other claims are written beside the members, not under a claims key").isFalse();
        JsonNode request = document.path("components").path("schemas").path("TokenInspectionRequest").path("properties").path("request");
        assertThat(request.path("type").asText()).as("the request description documents as a free-form object").isEqualTo("object");
    }

    private JsonNode document() throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString());
    }

    @Test
    void openValidateDocumentsBothResponseShapes() throws Exception {
        JsonNode document = objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString());

        JsonNode oneOf = document.path("paths").path("/open/validate").path("post").path("responses").path("200").path("content")
            .path("application/json").path("schema").path("oneOf");
        assertThat(oneOf).extracting(JsonNode::toString)
            .containsExactlyInAnyOrder("{\"type\":\"boolean\"}", "{\"$ref\":\"#/components/schemas/OpenAccessValidationResponse\"}");
        JsonNode denial =
            document.path("components").path("schemas").path("OpenAccessValidationResponse").path("properties").path("denial");
        assertThat(denial.path("enum")).extracting(JsonNode::asText).containsExactly("key_missing", "key_invalid", "rules");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "OpenAccessValidationResponse");
    }

    @Test
    void openSessionDocumentsItsResponse() throws Exception {
        JsonNode document = objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString());

        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/open/session", "200", "OpenSessionResponse");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "OpenSessionResponse");
    }

    private static String description(JsonNode paths, String path, String method) {
        return paths.path(path).path(method).path("description").asText();
    }

    @Test
    void currentUserEndpointsDocumentTheProfileShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/user/me", "200", "UserProfileResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/user/me/refresh_long_term_token", "200", "LongTermTokenResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/user/me/consents", "200", "UserConsentsResponse");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "LongTermTokenResponse", "userLongTermToken");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "UserConsentsResponse", "uuid", "userId", "consents");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "UserProfileResponse", "privileges", "token", "email", "uuid", "acceptedTOS");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "UserProfileResponse", "LongTermTokenResponse", "UserConsentsResponse");
        JsonNode profile = document.path("components").path("schemas").path("UserProfileResponse").path("properties");
        assertThat(profile.path("acceptedTOS").path("type").asText()).as("acceptedTOS is a boolean on the profile").isEqualTo("boolean");
        JsonNode consents = document.path("components").path("schemas").path("UserConsentsResponse").path("properties").path("consents");
        assertThat(consents.path("additionalProperties").path("type").asText()).isEqualTo("array");
    }

    @Test
    void openAccessValidationDocumentsTheGatewayShapes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/open/validate", "OpenAccessValidationRequest");
        JsonNode answers = document.path("paths").path("/open/validate").path("post").path("responses").path("200").path("content")
            .path("application/json").path("schema").path("oneOf");
        assertThat(answers.findValuesAsText("type")).as("the bare boolean answer").containsExactly("boolean");
        assertThat(answers.findValuesAsText("$ref")).as("the responseVersion 2 answer")
            .containsExactly("#/components/schemas/OpenAccessValidationResponse");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "OpenAccessValidationRequest", "apiKey", "ipAddress", "request", "responseVersion");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "OpenAccessValidationRequest");
        JsonNode request =
            document.path("components").path("schemas").path("OpenAccessValidationRequest").path("properties").path("request");
        assertThat(request.path("type").asText()).as("the request description documents as a free-form object").isEqualTo("object");
        assertThat(document.path("paths").path("/open/validate").properties()).extracting(Map.Entry::getKey).containsExactly("post");
    }

    @Test
    void apiKeyEndpointsDocumentTheirRecords() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/open/apiKey", "UserApiKeyRequest");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/open/apiKey", "200", "ApiKeyCreationResponse");
        OpenApiDocumentAssertions.assertRequestSchema(document, "post", "/apiKey/platform", "PlatformApiKeyRequest");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/apiKey/platform", "200", "ApiKeyCreationResponse");
        OpenApiDocumentAssertions.assertResponseSchema(document, "get", "/apiKey", "200", "ApiKeyPage");
        OpenApiDocumentAssertions.assertResponseSchema(document, "put", "/apiKey/{keyId}/revoke", "200", "ApiKeyMetadata");
        OpenApiDocumentAssertions
            .assertSchemaHasFields(document, "ApiKeyCreationResponse", "apiKey", "uuid", "displayPrefix", "keyType", "expiresAt");
        OpenApiDocumentAssertions.assertSchemaHasFields(
            document, "ApiKeyMetadata", "uuid", "displayPrefix", "keyType", "name", "email", "createdAt", "expiresAt", "revokedAt",
            "lastUsedAt"
        );
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "ApiKeyPage", "keys", "totalCount", "page", "size");
        OpenApiDocumentAssertions.assertSchemaDocumented(
            document, "UserApiKeyRequest", "PlatformApiKeyRequest", "ApiKeyCreationResponse", "ApiKeyMetadata", "ApiKeyPage"
        );
        JsonNode keyType = document.path("components").path("schemas").path("ApiKeyMetadata").path("properties").path("keyType");
        assertThat(keyType.path("enum")).extracting(JsonNode::asText).containsExactly("USER", "PLATFORM");
    }

    @Test
    void termsOfServiceEndpointsDocumentTheirMediaTypes() throws Exception {
        JsonNode document = document();

        OpenApiDocumentAssertions.assertMediaType(document, "get", "/tos/latest", "200", "text/html", "string");
        OpenApiDocumentAssertions.assertMediaType(document, "get", "/tos", "200", "text/plain", "boolean");
        OpenApiDocumentAssertions.assertResponseSchema(document, "post", "/tos/update", "200", "TermsOfServiceResponse");
        OpenApiDocumentAssertions.assertNoResponseBody(document, "post", "/tos/accept", "200");
        OpenApiDocumentAssertions.assertSchemaHasFields(document, "TermsOfServiceResponse", "uuid", "content", "dateUpdated");
        OpenApiDocumentAssertions.assertSchemaDocumented(document, "TermsOfServiceResponse");
        JsonNode update = document.path("paths").path("/tos/update").path("post").path("requestBody").path("content");
        assertThat(update.path("text/html").path("schema").path("type").asText()).isEqualTo("string");
    }
}
