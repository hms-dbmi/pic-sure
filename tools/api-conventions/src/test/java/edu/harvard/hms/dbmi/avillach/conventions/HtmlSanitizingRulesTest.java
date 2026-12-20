package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks {@code html-members-are-sanitized} against fixtures that take HTML as a String body and inside request models. */
class HtmlSanitizingRulesTest {

    private static final String FIXTURES_PACKAGE = "edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures";
    private static final String SERVICE = "services/fixture";
    private static final String INTERNAL = "services/internal-fixture";

    private static final ModuleRegistry REGISTRY =
        ModuleRegistry.parse(new StringReader(SERVICE + " = documented\n" + INTERNAL + " = internal: fixture engine\n"));

    private static final List<String> VIOLATIONS = SchemaRules.htmlMembersAreSanitized(REGISTRY, modules(true), List.of());

    private static Map<String, JavaClasses> modules(boolean withAdviceImport) {
        Map<String, JavaClasses> modules = new LinkedHashMap<>();
        List<String> packages = withAdviceImport
            ? List.of(FIXTURES_PACKAGE + ".rest", FIXTURES_PACKAGE + ".model", FIXTURES_PACKAGE + ".config")
            : List.of(FIXTURES_PACKAGE + ".rest", FIXTURES_PACKAGE + ".model");
        modules.put(SERVICE, new ClassFileImporter().importPackages(packages));
        modules.put(INTERNAL, new ClassFileImporter().importPackages(FIXTURES_PACKAGE + ".rest"));
        return modules;
    }

    private static void assertSilentOn(List<String> violations, String... fragments) {
        for (String fragment : fragments) {
            assertTrue(violations.stream().noneMatch(v -> v.contains(fragment)), fragment + " in " + violations);
        }
    }

    @Test
    void flagsAnHtmlStringBodyWithoutTheAnnotation() {
        String suffix = " takes an HTML @RequestBody String without @SanitizedHtml, so it is stored as posted";
        assertTrue(VIOLATIONS.contains(SERVICE + " :: HtmlBodyController#unsanitizedTerms" + suffix), String.join("\n", VIOLATIONS));
        assertTrue(VIOLATIONS.contains(SERVICE + " :: HtmlBodyController#describedBody" + suffix), String.join("\n", VIOLATIONS));
        assertTrue(VIOLATIONS.contains(SERVICE + " :: ClassConsumesController#inheritsHtml" + suffix), String.join("\n", VIOLATIONS));
    }

    @Test
    void passesASanitizedHtmlBodyAndAPlainTextBody() {
        assertSilentOn(VIOLATIONS, "#sanitizedTerms", "#plainNote");
    }

    @Test
    void flagsHtmlModelFieldsByNameAndByDescription() {
        String suffix = " carries HTML from a request body without @SanitizedHtml, so it is stored as posted";
        for (String member : List.of("BannerBody#bodyHtml", "BannerBody#footer", "BannerBody#hiddenHtml", "Callout#messageHtml",
            "SectionBase#introHtml")) {
            assertTrue(VIOLATIONS.contains(SERVICE + " :: " + member + suffix), member + " in\n" + String.join("\n", VIOLATIONS));
        }
    }

    @Test
    void passesSanitizedPlainIgnoredStaticNonStringAndResponseMembers() {
        assertSilentOn(
            VIOLATIONS, "#htmlContent", "#title", "#cachedHtml", "#DEFAULT_HTML", "#htmlParts", "#label", "Section#bodyHtml", "PageView"
        );
    }

    @Test
    void readsOnlyDocumentedModules() {
        assertSilentOn(VIOLATIONS, INTERNAL);
    }

    @Test
    void reportsNothingElse() {
        assertEquals(8, VIOLATIONS.size(), String.join("\n", VIOLATIONS));
    }

    @Test
    void flagsASanitizedStringBodyInAModuleThatDoesNotImportTheAdvice() {
        List<String> violations = SchemaRules.htmlMembersAreSanitized(REGISTRY, modules(false), List.of());

        assertTrue(
            violations.contains(
                SERVICE + " puts @SanitizedHtml on a @RequestBody String but no class lists SanitizedHtmlRequestBodyAdvice in an @Import,"
                    + " so the body is stored as posted"
            ),
            String.join("\n", violations)
        );
        assertEquals(9, violations.size(), String.join("\n", violations));
    }
}
