package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GateRulesTest {

    private static final JavaClasses BOOT_APPLICATION = new ClassFileImporter().importClasses(BootFixture.class);
    private static final JavaClasses PLAIN = new ClassFileImporter().importClasses(PlainFixture.class);
    private static final JavaClasses CONTRACT_TESTS = new ClassFileImporter().importClasses(OpenApiDocumentTest.class, ControllerAuditEventTest.class);

    private static ModuleRegistry registry(String text) {
        return ModuleRegistry.parse(new StringReader(text));
    }

    private static GateList gate(String text) {
        return GateList.parse("gate.txt", new StringReader(text));
    }

    @Test
    void findsModulesThatHoldProductionSources() {
        Set<String> modules = GateRules.sourceModules(List.of(
            "services/a/src/main/java/A.java",
            "services/a/src/main/java/b/B.java",
            "services/a/nested/src/main/java/N.java",
            "services/b/src/test/java/BTest.java",
            "services/c/pom.xml",
            "src/main/java/Root.java"
        ));

        assertEquals(Set.of("services/a", "services/a/nested"), modules);
    }

    @Test
    void flagsAnUnregisteredModuleWithABootApplication() {
        List<String> violations = GateRules.bootModulesAreRegistered(registry(""), Map.of("services/new", BOOT_APPLICATION));

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.get(0).startsWith("services/new declares @SpringBootApplication BootFixture"), violations.get(0));
    }

    @Test
    void passesARegisteredBootModuleAndAModuleWithNoApplication() {
        List<String> violations = GateRules.bootModulesAreRegistered(
            registry("services/known = internal: batch job\n"),
            Map.of("services/known", BOOT_APPLICATION, "libs/plain", PLAIN)
        );

        assertTrue(violations.isEmpty(), violations.toString());
    }

    @Test
    void flagsADockerfileThatIsNeitherBuiltNorExempt() {
        List<String> violations = GateRules.dockerfilesAreBuiltOrExempt(List.of("services/a/Dockerfile"), gate(""));

        assertEquals(List.of(
            "services/a/Dockerfile is neither built nor exempt in gate.txt (add it with its build context, or as exempt: <reason>)"
        ), violations);
    }

    @Test
    void flagsABaselineImageAMissingContextAndAStaleImage() {
        List<String> violations = GateRules.dockerfilesAreBuiltOrExempt(
            List.of("services/a/Dockerfile", "services/b/Dockerfile"),
            gate("services/a/Dockerfile baseline\nservices/b/Dockerfile\nservices/gone/Dockerfile services/gone\n")
        );

        assertEquals(3, violations.size(), violations.toString());
        assertTrue(violations.get(0).contains("services/a/Dockerfile is on a baseline"), violations.get(0));
        assertTrue(violations.get(1).contains("services/b/Dockerfile names no build context"), violations.get(1));
        assertTrue(violations.get(2).contains("lists services/gone/Dockerfile, which is not a Dockerfile git tracks"), violations.get(2));
    }

    @Test
    void passesBuiltAndExemptDockerfiles() {
        List<String> violations = GateRules.dockerfilesAreBuiltOrExempt(
            List.of("services/a/Dockerfile", "services/a/dev.Dockerfile"),
            gate("services/a/Dockerfile services/a\nservices/a/dev.Dockerfile exempt: local development only\n")
        );

        assertTrue(violations.isEmpty(), violations.toString());
    }

    @Test
    void flagsAModuleOutsideTheFormatGateAndAStaleEntry() {
        List<String> violations = GateRules.sourceModulesAreFormatGated(
            Set.of("services/a", "services/b", "services/c"),
            gate("services/a\nservices/b baseline\nservices/gone exempt: removed\n")
        );

        assertEquals(2, violations.size(), violations.toString());
        assertTrue(violations.get(0).startsWith("services/c is in neither the format check nor its baseline"), violations.get(0));
        assertTrue(violations.get(1).contains("lists services/gone, which is not a module with sources"), violations.get(1));
    }

    @Test
    void flagsADocumentedModuleMissingItsContractTests() {
        List<String> violations = GateRules.documentedModulesHaveContractTests(
            registry("services/bare = documented\nservices/untested = documented\nservices/internal = internal: not a client API\n"),
            Map.of("services/bare", PLAIN)
        );

        assertEquals(List.of(
            "services/bare is documented but has no OpenApiDocumentTest",
            "services/bare is documented but has no *AuditEventTest",
            "services/untested is documented but has no OpenApiDocumentTest",
            "services/untested is documented but has no *AuditEventTest"
        ), violations);
    }

    @Test
    void passesADocumentedModuleWithBothContractTests() {
        List<String> violations = GateRules.documentedModulesHaveContractTests(
            registry("services/ok = documented\n"),
            Map.of("services/ok", CONTRACT_TESTS)
        );

        assertTrue(violations.isEmpty(), violations.toString());
    }

    @Test
    void flagsAModuleWithSourcesThatWasNotCompiled() {
        List<String> violations = GateRules.sourceModulesAreCompiled(Set.of("services/a"), Set.of("services/b"));

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.get(0).startsWith("services/a has sources but was not compiled"), violations.get(0));
        assertTrue(GateRules.sourceModulesAreCompiled(Set.of("services/b"), Set.of("services/b")).isEmpty());
    }

    /** Stands in for a service's application class. */
    @SpringBootApplication
    static class BootFixture {}

    /** Stands in for a module with no application class and no contract tests. */
    static class PlainFixture {}

    /** Named like a service's served-document test. */
    static class OpenApiDocumentTest {}

    /** Named like a service's audit label test. */
    static class ControllerAuditEventTest {}
}
