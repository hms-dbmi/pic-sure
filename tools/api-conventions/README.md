# api-conventions

These rules hold every service in the reactor to the same API, security, audit and test conventions. They run in CI on every pull request, and a violation fails the build.

A failure names the rule, then each place that breaks it:

```text
handler-has-audit-event failed with 1 violation(s):
  services/pic-sure-operations-service :: BannerController#activeBanners has no @AuditEvent, so it is audited as UNLABELED
```

Find the rule name in the table below. Its section shows the fix and links to the code that checks it.

## Run the rules

```bash
make build    # compile the reactor, including test classes
make verify   # run only these rules
```

Run `make build` again after you edit a class. The rules read compiled classes, so `make verify` on its own checks the previous build and can pass code that breaks a rule.

## All rules

"Documented" and "gateway-labelled" mean the modules marked `documented` and `gateway-labelled` in [`api-modules.properties`](src/test/resources/api-modules.properties).

| Rule | Requires | Covers |
|---|---|---|
| **API documentation** | | |
| [`controller-tagged-or-hidden`](#controller-tagged-or-hidden) | A controller has `@Tag` or `@Hidden`, not both | Documented |
| [`tag-is-complete`](#tag-is-complete) | `@Tag` has a name and a description | Documented |
| [`operation-has-summary`](#operation-has-summary) | A handler has `@Operation` with a summary | Documented |
| [`responses-are-declared`](#responses-are-declared) | A handler declares its responses, including a 2xx | Documented |
| [`docs-do-not-restate-authorities`](#docs-do-not-restate-authorities) | Descriptions do not repeat the guard's authorities | Documented |
| **Request and response types** | | |
| [`typed-handler-signatures`](#typed-handler-signatures) | Bodies and returns are concrete types | Documented |
| [`schema-documented-models`](#schema-documented-models) | Models have `@Schema` descriptions and examples | Documented, shared models |
| [`no-entity-parameters`](#no-entity-parameters) | No handler binds an `@Entity` | Every module |
| **Request mappings** | | |
| [`no-trailing-slash`](#no-trailing-slash) | Mapping paths do not end in `/` | Documented |
| [`path-variables-in-template`](#path-variables-in-template) | A named `@PathVariable` is in the path | Every module |
| [`request-mapping-names-method`](#request-mapping-names-method) | A handler's `@RequestMapping` names its verbs | Every module |
| [`get-has-no-consumes`](#get-has-no-consumes) | A GET handler does not set `consumes` | Every module |
| **Authorization** | | |
| [`handler-declares-authorization`](#handler-declares-authorization) | A handler has `@PreAuthorize` or `@PublicEndpoint` | PSAMA |
| [`preauthorize-uses-standard-form`](#preauthorize-uses-standard-form) | `@PreAuthorize` uses `hasAuthority` or `hasAnyAuthority` | Every module |
| [`preauthorize-only-on-handlers`](#preauthorize-only-on-handlers) | `@PreAuthorize` is on handler methods only | Every module |
| [`guards-enable-method-security`](#guards-enable-method-security) | A module with guards has `@EnableMethodSecurity` | Every module |
| [`no-replaced-security-annotations`](#no-replaced-security-annotations) | No `@RolesAllowed`, `@PermitAll`, `@DenyAll` or `@Secured` | Every module |
| [`no-role-checks`](#no-role-checks) | No `hasRole`, `hasAnyRole` or `isUserInRole` calls | Every module |
| **Audit labels** | | |
| [`handler-has-audit-event`](#handler-has-audit-event) | A handler has `@AuditEvent` | Every module |
| [`internal-handlers-use-internal-audit-action`](#internal-handlers-use-internal-audit-action) | `internal_` actions match `/internal/` paths | Every module |
| [`gateway-audit-table-matches-handler-labels`](#gateway-audit-table-matches-handler-labels) | The gateway's audit table gives each handler its own `@AuditEvent` label | Gateway-labelled |
| **Error handling** | | |
| [`catch-all-advice-extends-base`](#catch-all-advice-extends-base) | A catch-all advice extends `ResponseEntityExceptionHandler` | Every module |
| **Configuration** | | |
| [`value-strings-well-formed`](#value-strings-well-formed) | `@Value` placeholders are closed and name a plain key | Every module |
| [`value-keys-declared`](#value-keys-declared) | Every `@Value` key is in the module's metadata file | Every module |
| [`property-metadata-complete`](#property-metadata-complete) | Metadata entries have a name, type and description | Every module |
| **Docker images** | | |
| [`base-images-pinned`](#base-images-pinned) | `FROM` pins external images by digest | Every tracked Dockerfile |
| **Tests** | | |
| [`no-constructor-parameter-mocks`](#no-constructor-parameter-mocks) | Test constructors take no `@Mock` | Every module's tests |
| [`test-methods-are-annotated`](#test-methods-are-annotated) | Test methods have a JUnit annotation | Every module's tests |
| **Module registry** | | |
| [`controller-module-is-registered`](#controller-module-is-registered) | A module with a controller is in `api-modules.properties` | Every module |
| [`documented-module-has-controllers`](#documented-module-has-controllers) | A `documented` module has a controller | Documented |

In the examples below, red lines break the rule and green lines satisfy it. The Javadoc behind each "Rule code" link covers the edge cases.

## API documentation

### `controller-tagged-or-hidden`

Every controller has exactly one of `@Tag` or `@Hidden`. Use `@Hidden` to leave a controller out of the published document.

```diff
+@Tag(name = "Banners", description = "Site banners shown to every user.")
 @RestController
 @RequestMapping("/banners")
 public class BannerController { ... }
```

Rule code: [`SwaggerRules.tagOrHidden`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SwaggerRules.java#L26)

### `tag-is-complete`

Every `@Tag` has a name and a description, and neither is blank.

```diff
-@Tag(name = "Banners")
+@Tag(name = "Banners", description = "Site banners shown to every user.")
 @RestController
 public class BannerController { ... }
```

Rule code: [`SwaggerRules.tagIsComplete`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SwaggerRules.java#L47)

### `operation-has-summary`

Every handler in a tagged controller has an `@Operation` with a summary, unless the handler is `@Hidden`.

```diff
+@Operation(summary = "List active banners")
 @GetMapping("/active")
 public List<Banner> activeBanners() { ... }
```

Rule code: [`SwaggerRules.operationHasSummary`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SwaggerRules.java#L70)

### `responses-are-declared`

Every handler in a tagged controller declares at least one 2xx `@ApiResponse`, unless the handler is `@Hidden`. Each response needs a valid code and a description.

```diff
 @Operation(summary = "Get a banner")
+@ApiResponse(responseCode = "200", description = "The banner.")
 @ApiResponse(responseCode = "404", description = "No banner has this id.")
 @GetMapping("/{id}")
 public Banner banner(@PathVariable("id") UUID id) { ... }
```

Rule code: [`SwaggerRules.responsesAreDeclared`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SwaggerRules.java#L113)

### `docs-do-not-restate-authorities`

`@Tag` and `@Operation` text does not name an authority that the module's guards require. The published document already adds "Required authorities: ..." from `@PreAuthorize`, and a second copy goes stale.

```diff
-@Operation(summary = "Delete a user", description = "Requires SUPER_ADMIN.")
+@Operation(summary = "Delete a user")
 @PreAuthorize("hasAuthority('SUPER_ADMIN')")
 @DeleteMapping("/users/{id}")
 public void deleteUser(@PathVariable("id") UUID id) { ... }
```

Rule code: [`SwaggerRules.documentationDoesNotRestateAuthorities`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SwaggerRules.java#L181)

## Request and response types

### `typed-handler-signatures`

A handler's `@RequestBody` and return type name a concrete type, so the published schema tells a client what to send and what comes back. This applies to hidden controllers too.

```diff
 @GetMapping("/{id}")
-public ResponseEntity<?> banner(@PathVariable("id") UUID id) { ... }
+public ResponseEntity<Banner> banner(@PathVariable("id") UUID id) { ... }
```

- Rejected at any depth: `Object`, wildcards, type variables, raw wrappers such as `ResponseEntity`, maps, `JsonNode`, `Page`, `Slice` and `@Entity` classes.
- If the handler returns `ResponseEntity<?>` to cover an error body, declare the success type and throw an exception for the error.

Rule code: [`SignatureRules.typedHandlerSignatures`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SignatureRules.java#L52)

### `schema-documented-models`

Every model a handler binds or returns has a `@Schema` description on the type and on each field. Fields that hold values also need an example. The rule follows nested models, including those in the two shared model libraries, `pic-sure-api-model` and `pic-sure-hpds-model`.

```diff
+@Schema(description = "A study a researcher can query.")
 public record Study(
-    String accession,
-    boolean open
+    @Schema(description = "The study accession.", example = "phs000007") String accession,
+    @Schema(description = "Whether every researcher may query the study.") boolean open
 ) {}
```

- No example needed: booleans, enums, maps, Jackson trees and nested models.
- Enums need a description on the type and on each constant.
- Skipped: `@JsonIgnore` and `@Schema(hidden = true)` fields.
- Take example values from the [`@Schema` convention](../../libs/pic-sure-openapi/README.md#the-schema-convention).

Rule code: [`SchemaRules.documentedModels`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SchemaRules.java#L64)

### `no-entity-parameters`

No handler parameter is, or contains, an `@Entity` class. A bound entity lets a caller set any column Jackson can reach. Bind a request record with only the fields the endpoint accepts, and map it to the entity in the service.

```diff
 @PostMapping("/role")
-public RoleView createRole(@RequestBody Role role) { ... }
+public RoleView createRole(@RequestBody CreateRoleRequest request) { ... }
```

Rule code: [`EntityBoundaryRules.noEntityParameters`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/EntityBoundaryRules.java#L30)

## Request mappings

### `no-trailing-slash`

No controller mapping path ends in `/`. Spring 6 matches only the declared form, so `/dataset/named/{id}/` returns 404 to a client that calls `/dataset/named/{id}`.

```diff
-@GetMapping("/dataset/named/{id}/")
+@GetMapping("/dataset/named/{id}")
 public NamedDataset namedDataset(@PathVariable("id") UUID id) { ... }
```

For the root of a class-level path, write `@GetMapping` with no path instead of `@GetMapping("/")`.

Rule code: [`MappingPathRules.noTrailingSlash`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/MappingPathRules.java#L22)

### `path-variables-in-template`

A `@PathVariable` that names its variable matches a `{name}` in the handler's path. Without a match, Spring returns 500 for every request to that handler.

```diff
-@GetMapping("/users/{id}")
+@GetMapping("/users/{userId}")
 public UserView user(@PathVariable("userId") UUID userId) { ... }
```

A `@PathVariable` with no explicit name is not checked.

Rule code: [`RoutingRules.pathVariablesAppearInTemplate`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/RoutingRules.java#L36)

### `request-mapping-names-method`

A handler method with `@RequestMapping` names its HTTP verbs. Without them the endpoint answers every verb. Prefer `@GetMapping`, `@PostMapping` and the rest, or set `method`.

```diff
-@RequestMapping("/query/sync")
+@PostMapping("/query/sync")
 public QueryResult querySync(@RequestBody QueryRequest request) { ... }
```

`@RequestMapping` on a class only sets a path prefix, so it needs no verb.

Rule code: [`RequestMethodRules.requestMappingNamesMethod`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/RequestMethodRules.java#L21)

### `get-has-no-consumes`

A GET handler does not set `consumes`. A GET has no body, so clients send no `Content-Type` and Spring never matches the request to the handler. The caller gets a 415, or another handler answers.

```diff
-@GetMapping(path = "/accessRule/allTypes", consumes = "application/json")
+@GetMapping("/accessRule/allTypes")
 public List<String> allTypes() { ... }
```

If the class's `@RequestMapping` sets `consumes`, put `consumes = "*/*"` on the GET handler.

Rule code: [`ContentTypeRules.getDoesNotNarrowConsumes`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/ContentTypeRules.java#L27)

## Authorization

### `handler-declares-authorization`

Every PSAMA handler has exactly one of `@PreAuthorize` or `@PublicEndpoint`, on the method. PSAMA is the only module covered, because it is the only one whose handlers decide their own authorization.

```diff
+@PublicEndpoint(Access.AUTHENTICATED)
 @GetMapping("/user/me")
 public UserView me() { ... }
```

- `Access.AUTHENTICATED`: any logged-in caller may use the endpoint.
- `Access.ANONYMOUS`: no token needed. The route must also be listed in `security.public-routes.shipped`.
- `@PublicEndpoint` does not open an endpoint. It records the decision, and PSAMA's filter chain enforces it.

Rule code: [`SecurityRules.handlersDeclareAuthorization`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L182)

### `preauthorize-uses-standard-form`

`@PreAuthorize` is `hasAuthority('A')` or `hasAnyAuthority('A', 'B')`, with literal names. `hasRole('ADMIN')` looks for `ROLE_ADMIN`, and no authority in this reactor has that prefix, so it denies everyone.

```diff
-@PreAuthorize("hasRole('ADMIN')")
+@PreAuthorize("hasAnyAuthority('ADMIN', 'SUPER_ADMIN')")
 @GetMapping("/users")
 public List<UserView> users() { ... }
```

Each name must be a field of PSAMA's [`AuthNaming.AuthRoleNaming`](../../services/pic-sure-auth-microapp/pic-sure-auth-services/src/main/java/edu/harvard/hms/dbmi/avillach/auth/utils/AuthNaming.java). Add a new authority there first.

Rule code: [`SecurityRules.preAuthorizeNamesAuthorities`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L132)

### `preauthorize-only-on-handlers`

`@PreAuthorize` goes on controller handler methods, not on classes or service methods. Spring enforces it in those places, but the published document does not show it.

```diff
-@PreAuthorize("hasAuthority('ADMIN')")
 @RestController
 public class UserController {

+    @PreAuthorize("hasAuthority('ADMIN')")
     @GetMapping("/users")
     public List<UserView> users() { ... }
 }
```

Rule code: [`SecurityRules.preAuthorizeOnlyOnHandlers`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L105)

### `guards-enable-method-security`

A module that uses `@PreAuthorize` has a class with `@EnableMethodSecurity`. Without it, Spring ignores every guard in the module.

```diff
 @Configuration
+@EnableMethodSecurity
 public class SecurityConfig { ... }
```

`prePostEnabled = false` also fails, because it turns the guards off.

Rule code: [`SecurityRules.methodSecurityEnabled`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L155)

### `no-replaced-security-annotations`

No class or method uses `@RolesAllowed`, `@PermitAll`, `@DenyAll` or `@Secured`. Spring ignores them here, so they protect nothing.

```diff
-@RolesAllowed("ADMIN")
+@PreAuthorize("hasAuthority('ADMIN')")
 @GetMapping("/users")
 public List<UserView> users() { ... }
```

Rule code: [`SecurityRules.noReplacedSecurityAnnotations`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L76)

### `no-role-checks`

No code calls `hasRole`, `hasAnyRole` or `isUserInRole`. This is the `ROLE_` prefix problem from `preauthorize-uses-standard-form`, caught in filter chains and request checks.

```diff
 http.authorizeHttpRequests(auth -> auth
-    .requestMatchers("/admin/**").hasRole("ADMIN")
+    .requestMatchers("/admin/**").hasAuthority("ADMIN")
     .anyRequest().authenticated()
 );
```

Rule code: [`SecurityRules.noRoleChecks`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/SecurityRules.java#L215)

## Audit labels

### `handler-has-audit-event`

Every handler has `@AuditEvent`, which gives its requests a type and an action in the audit log. Without it they are logged as `UNLABELED`. No module is exempt.

```diff
+@AuditEvent(type = "OTHER", action = "banner.list_active")
 @GetMapping("/active")
 public List<Banner> activeBanners() { ... }
```

Rule code: [`AuditRules.auditEventOnEveryHandler`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/AuditRules.java#L46)

### `internal-handlers-use-internal-audit-action`

If a handler's path has an `internal` segment, its audit action starts with `internal_`. No other handler uses that prefix. An audit search can then separate service-to-service calls from client calls.

```diff
-@AuditEvent(type = "OTHER", action = "query.read")
+@AuditEvent(type = "OTHER", action = "internal_query.read")
 @GetMapping("/internal/queries/{picsureId}")
 public StoredQuery query(@PathVariable("picsureId") UUID picsureId) { ... }
```

- Name the action `internal_<resource>.<verb>`. The rule checks only the prefix.
- Split a handler that maps both internal and public paths into two.
- After a rename, update the test that pins the label and any saved audit search that uses it.

Rule code: [`AuditRules.internalHandlersUseInternalAuditAction`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/AuditRules.java#L71)

### `gateway-audit-table-matches-handler-labels`

The query and operations services send no audit events of their own, so the gateway's event is the only record of their requests. The gateway labels that event from `picsure.gateway.audit.routes` in its [`application.yml`](../../services/pic-sure-gateway/src/main/resources/application.yml). For every public handler in those services, the table gives the same type and action as the handler's `@AuditEvent`. A request that matches no entry is logged as `OTHER`.

For a `DELETE /operations/configuration/admin/{id}` handler with `@AuditEvent(type = "ADMIN", action = "configuration.delete")`:

```diff
 picsure:
   gateway:
     audit:
       routes:
+        - pattern: '^/operations/configuration/admin/[^/]+$'
+          method: DELETE
+          event-type: ADMIN
+          action: configuration.delete
```

- The first matching entry wins, so put a specific pattern above a general one.
- Remove an entry when its handler goes away. An entry that is the first match for no handler fails too, except `mcp.request`.
- Mark a service that sends no audit events with its gateway route id: `documented; gateway-labelled: operations`.
- Paths with an `internal` segment are not checked, because the gateway does not route them.

Rule code: [`AuditRules.gatewayAuditTableMatchesHandlerLabels`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/AuditRules.java#L118)

## Error handling

### `catch-all-advice-extends-base`

A `@ControllerAdvice` or `@RestControllerAdvice` that handles `Exception`, `RuntimeException` or `Throwable` extends `ResponseEntityExceptionHandler`. Otherwise client errors that Spring would answer with a 4xx, such as an unreadable body or a wrong method, become 500s.

```diff
 @RestControllerAdvice
-public class ErrorAdvice {
+public class ErrorAdvice extends ResponseEntityExceptionHandler {

     @ExceptionHandler(Exception.class)
     public ResponseEntity<ErrorBody> unexpected(Exception e) { ... }
 }
```

- Override `handleExceptionInternal` to keep the service's own error body.
- If the service already handles an exception the base class handles, move that code into the base-class override. Spring will not start with both.

Rule code: [`ExceptionAdviceRules.catchAllAdviceExtendsBaseHandler`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/ExceptionAdviceRules.java#L36)

## Configuration

### `value-strings-well-formed`

Every `@Value` placeholder is closed and names a plain key. Spring does not fail on a malformed one. It injects the text `${mail.subject` as the value.

```diff
-@Value("${mail.subject")
+@Value("${mail.subject}")
 private String subject;
```

Rule code: [`ConfigurationRules.valueStringsAreWellFormed`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/ConfigurationRules.java#L40)

### `value-keys-declared`

Every key a module reads with `@Value` is declared in its `src/main/resources/META-INF/additional-spring-configuration-metadata.json`. That file is the module's one list of settings, and IDEs use it for completion.

For a class that reads `@Value("${mail.subject}")`:

```diff
 {
   "properties": [
+    {
+      "name": "mail.subject",
+      "type": "java.lang.String",
+      "description": "Subject line of the access-grant email."
+    }
   ]
 }
```

Add a `defaultValue` when the `@Value` has one.

Rule code: [`ConfigurationRules.valueKeysAreDeclared`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/ConfigurationRules.java#L62)

### `property-metadata-complete`

Every entry in that metadata file has a name, a type and a description, and no name appears twice.

```diff
 {
   "properties": [
     {
       "name": "mail.subject",
-      "type": "java.lang.String"
+      "type": "java.lang.String",
+      "description": "Subject line of the access-grant email."
     }
   ]
 }
```

Rule code: [`ConfigurationRules.metadataIsComplete`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/ConfigurationRules.java#L84)

## Docker images

### `base-images-pinned`

Every `FROM` that names an external image pins it by digest, so two builds of one commit use the same base. Keep the tag so people can read the version.

```diff
-FROM amazoncorretto:25-alpine
+FROM amazoncorretto:25-alpine@sha256:<digest>
```

- Copy the digest from another Dockerfile in this repository that uses the image, or run `docker buildx imagetools inspect <image:tag>`.
- Exempt: `FROM scratch`, and a stage declared earlier in the same file.

Rule code: [`DockerfileRules.baseImagesArePinned`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/DockerfileRules.java#L86)

## Tests

Both rules read classes whose names end in `Test`, `Tests` or `IT`.

### `no-constructor-parameter-mocks`

No test class constructor takes a `@Mock`. JUnit creates that mock before Mockito starts strict stubbing, so Mockito never reports an unused or mismatched stub on it. Use a field and `@BeforeEach`.

```diff
 @ExtendWith(MockitoExtension.class)
 class BannerServiceTest {

-    private final BannerService service;
-
-    BannerServiceTest(@Mock BannerRepository repository) {
-        service = new BannerService(repository);
-    }
+    @Mock
+    private BannerRepository repository;
+
+    private BannerService service;
+
+    @BeforeEach
+    void setUp() {
+        service = new BannerService(repository);
+    }
 }
```

Rule code: [`TestConventionRules.noConstructorParameterMocks`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/TestConventionRules.java#L35)

### `test-methods-are-annotated`

A `void` method with no parameters in a test class has a JUnit annotation. Without one it compiles and looks like a test, but never runs. Make helper methods `private`.

```diff
+@Test
 void expiredBannerIsHidden() { ... }
```

Rule code: [`TestConventionRules.testMethodsAreAnnotated`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/TestConventionRules.java#L65)

## Module registry

[`api-modules.properties`](src/test/resources/api-modules.properties) lists every module that has a controller and says whether clients use its API. These two rules keep the list accurate.

### `controller-module-is-registered`

Every module with a controller is listed, as `documented` or as `internal: <reason>`. Use `internal` when clients never call it.

```diff
+services/pic-sure-example-service = documented
```

Rule code: [`RegistryRules.controllerModulesAreRegistered`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/RegistryRules.java#L42)

### `documented-module-has-controllers`

Every module marked `documented` was compiled and has a controller. Remove the entry when a module goes away. If the module still exists, run `make build`.

```diff
-services/pic-sure-retired-service = documented
```

Rule code: [`RegistryRules.documentedModulesYieldControllers`](src/main/java/edu/harvard/hms/dbmi/avillach/conventions/RegistryRules.java#L20)

## How it works

- **It runs after the reactor.** The root pom's `<modules>` does not list this module, because Maven gives no guarantee that a listed module runs last.
- **It reads `target/classes` and `target/test-classes`.** Services are packaged as Spring Boot jars, which hide their classes from other modules, so this module cannot depend on them.
- **It matches annotations by name.** The rule code needs neither Spring nor Swagger on its classpath.
- **It does not read the served OpenAPI document.** Each service's `OpenApiDocumentTest` checks that.

IntelliJ does not import this module with the reactor. Open it separately, and set `-Dreactor.root=<repo root>` on test runs started from the IDE.
