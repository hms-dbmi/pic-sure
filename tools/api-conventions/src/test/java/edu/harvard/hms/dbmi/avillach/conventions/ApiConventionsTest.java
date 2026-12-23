package edu.harvard.hms.dbmi.avillach.conventions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClasses;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Applies the rules to this reactor. Every rule reports its whole list, so one run names every problem
 * rather than the first. The swagger rules cover the modules the registry marks documented; the
 * authorization rules cover every compiled module, because an unenforced guard is a problem wherever it sits.
 * {@code handler-declares-authorization} covers PSAMA alone, the one module whose authorization lives in its own handlers.
 * The test conventions cover every module's compiled tests rather than its main classes.
 * {@code service-module-in-every-gate} reads the files git tracks as well as the compiled modules.
 */
class ApiConventionsTest {

    private static final List<String> PSAMA_ONLY = List.of("services/pic-sure-auth-microapp/pic-sure-auth-services");

    private static ModuleRegistry registry;
    private static Map<String, JavaClasses> modules;
    private static Map<String, JavaClasses> testModules;
    private static Path reactorRoot;

    @BeforeAll
    static void importReactor() {
        registry = ModuleRegistry.load();
        reactorRoot = Path.of(System.getProperty("reactor.root"));
        modules = ReactorModules.discover(reactorRoot);
        testModules = ReactorModules.discoverTests(reactorRoot);
    }

    @Test
    void everyDocumentedModuleYieldsControllers() {
        report("documented-module-has-controllers", RegistryRules.documentedModulesYieldControllers(registry, modules));
    }

    @Test
    void everyModuleWithAControllerIsRegistered() {
        report("controller-module-is-registered", RegistryRules.controllerModulesAreRegistered(registry, modules));
    }

    @Test
    void everyModuleIsInEveryGate() {
        List<String> tracked = TrackedFiles.list(reactorRoot);
        Set<String> sourceModules = GateRules.sourceModules(tracked);
        List<String> dockerfiles = tracked.stream().filter(DockerfileRules::isDockerfile).toList();
        List<String> violations = new ArrayList<>();
        violations.addAll(GateRules.bootModulesAreRegistered(registry, modules));
        violations.addAll(GateRules.dockerfilesAreBuiltOrExempt(dockerfiles, GateList.load(reactorRoot, GateRules.DOCKER_IMAGES)));
        violations.addAll(GateRules.sourceModulesAreFormatGated(sourceModules, GateList.load(reactorRoot, GateRules.FORMAT_MODULES)));
        violations.addAll(GateRules.documentedModulesHaveContractTests(registry, testModules));
        violations.addAll(GateRules.sourceModulesAreCompiled(sourceModules, modules.keySet()));
        report("service-module-in-every-gate", violations);
    }

    @Test
    void everyControllerIsTaggedOrHidden() {
        report("controller-tagged-or-hidden", overDocumentedModules(SwaggerRules::tagOrHidden));
    }

    @Test
    void everyTagIsComplete() {
        report("tag-is-complete", overDocumentedModules(SwaggerRules::tagIsComplete));
    }

    @Test
    void everyHandlerHasAnOperationSummary() {
        report("operation-has-summary", overDocumentedModules(SwaggerRules::operationHasSummary));
    }

    @Test
    void everyHandlerDeclaresItsResponses() {
        report("responses-are-declared", overDocumentedModules(SwaggerRules::responsesAreDeclared));
    }

    @Test
    void documentationDoesNotRestateGuardedAuthorities() {
        report("docs-do-not-restate-authorities", overDocumentedModules(SwaggerRules::documentationDoesNotRestateAuthorities));
    }

    @Test
    void noMappingPathEndsInASlash() {
        report("no-trailing-slash", overDocumentedModules(MappingPathRules::noTrailingSlash));
    }

    @Test
    void noHandlerUsesAReplacedSecurityAnnotation() {
        report("no-replaced-security-annotations", overAllModules(SecurityRules::noReplacedSecurityAnnotations));
    }

    @Test
    void preAuthorizeSitsOnlyOnHandlers() {
        report("preauthorize-only-on-handlers", overAllModules(SecurityRules::preAuthorizeOnlyOnHandlers));
    }

    @Test
    void preAuthorizeNamesKnownAuthoritiesInTheStandardForm() {
        Set<String> known = SecurityRules.knownAuthorities(modules, SecurityRules.KNOWN_AUTHORITIES_CLASS);
        report("preauthorize-uses-standard-form", overAllModules((module, classes) -> SecurityRules.preAuthorizeNamesAuthorities(module, classes, known)));
    }

    @Test
    void everyModuleWithGuardsEnablesMethodSecurity() {
        report("guards-enable-method-security", overAllModules(SecurityRules::methodSecurityEnabled));
    }

    @Test
    void noCodeChecksARolePrefix() {
        report("no-role-checks", overAllModules(SecurityRules::noRoleChecks));
    }

    @Test
    void catchAllExceptionAdviceKeepsFrameworkStatuses() {
        report("catch-all-advice-extends-base", overAllModules(ExceptionAdviceRules::catchAllAdviceExtendsBaseHandler));
    }

    @Test
    void everyHandlerCarriesAnAuditEvent() {
        report("handler-has-audit-event", overAllModules(AuditRules::auditEventOnEveryHandler));
    }

    @Test
    void everyInternalHandlerUsesAnInternalAuditAction() {
        report("internal-handlers-use-internal-audit-action", overAllModules(AuditRules::internalHandlersUseInternalAuditAction));
    }

    @Test
    void everyNamedPathVariableAppearsInAMappedPath() {
        report("path-variables-in-template", overAllModules(RoutingRules::pathVariablesAppearInTemplate));
    }

    @Test
    void everyValueStringIsWellFormed() {
        report("value-strings-well-formed", overAllModules(ConfigurationRules::valueStringsAreWellFormed));
    }

    @Test
    void everyValueKeyIsDeclared() {
        report(
            "value-keys-declared",
            overAllModules((module, classes) -> ConfigurationRules.valueKeysAreDeclared(module, classes, metadata(module).declared()))
        );
    }

    @Test
    void everyPropertyMetadataFileIsComplete() {
        report("property-metadata-complete", overAllModules((module, classes) -> ConfigurationRules.metadataIsComplete(module, metadata(module))));
    }

    @Test
    void everyRequestMappingHandlerNamesItsVerbs() {
        report("request-mapping-names-method", overAllModules(RequestMethodRules::requestMappingNamesMethod));
    }

    @Test
    void noGetHandlerNarrowsConsumes() {
        report("get-has-no-consumes", overAllModules(ContentTypeRules::getDoesNotNarrowConsumes));
    }

    private static PropertyMetadata metadata(String module) {
        return PropertyMetadata.load(reactorRoot.resolve(module).resolve("target/classes"));
    }

    @Test
    void everyPsamaHandlerDeclaresItsAuthorization() {
        report("handler-declares-authorization", overModules(PSAMA_ONLY, SecurityRules::handlersDeclareAuthorization));
    }

    private static List<String> overModules(List<String> scope, Rule rule) {
        List<String> violations = new ArrayList<>();
        for (String module : scope) {
            JavaClasses classes = modules.get(module);
            if (classes == null) {
                violations.add(module + " is not a compiled module; build the reactor first");
            } else {
                violations.addAll(rule.apply(module, classes));
            }
        }
        return violations;
    }

    @Test
    void noHandlerBindsAnEntity() {
        Set<String> entities = EntityBoundaryRules.entityTypes(modules);
        report("no-entity-parameters", overAllModules((module, classes) -> EntityBoundaryRules.noEntityParameters(module, classes, entities)));
    }

    @Test
    void everyHandlerSignatureIsTyped() {
        Set<String> entities = EntityBoundaryRules.entityTypes(modules);
        report(
            "typed-handler-signatures",
            overDocumentedModules((module, classes) -> SignatureRules.typedHandlerSignatures(module, classes, entities))
        );
    }

    @Test
    void everyReachableModelIsDocumented() {
        report("schema-documented-models", SchemaRules.documentedModels(registry, modules, SchemaRules.SHARED_MODEL_MODULES));
    }

    @Test
    void noTestConstructorTakesAMock() {
        report("no-constructor-parameter-mocks", overAllTestModules(TestConventionRules::noConstructorParameterMocks));
    }

    @Test
    void everyTestShapedMethodIsAnnotated() {
        report("test-methods-are-annotated", overAllTestModules(TestConventionRules::testMethodsAreAnnotated));
    }

    private static List<String> overAllModules(Rule rule) {
        List<String> violations = new ArrayList<>();
        modules.forEach((module, classes) -> violations.addAll(rule.apply(module, classes)));
        return violations;
    }

    private static List<String> overAllTestModules(Rule rule) {
        List<String> violations = new ArrayList<>();
        testModules.forEach((module, classes) -> violations.addAll(rule.apply(module, classes)));
        return violations;
    }

    private static List<String> overDocumentedModules(Rule rule) {
        List<String> violations = new ArrayList<>();
        for (String module : registry.documentedModules()) {
            JavaClasses classes = modules.get(module);
            if (classes != null) {
                violations.addAll(rule.apply(module, classes));
            }
        }
        return violations;
    }

    private static void report(String rule, List<String> violations) {
        assertTrue(
            violations.isEmpty(),
            () -> rule + " failed with " + violations.size() + " violation(s):\n  " + String.join("\n  ", violations)
        );
    }

    @FunctionalInterface
    private interface Rule {
        List<String> apply(String module, JavaClasses classes);
    }
}
