package edu.harvard.hms.dbmi.avillach.conventions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;

/**
 * {@code service-module-in-every-gate}: a module or image joins every CI gate, or is exempt from it with a reason.
 *
 * <p>Each gate used to keep its own hand-written list, so a service could join the root pom's {@code <modules>}
 * and nothing forced it into the image build, the format check or the convention registry. The image build and
 * the format check now read their lists from {@link #DOCKER_IMAGES} and {@link #FORMAT_MODULES}, and these checks
 * hold those lists, the registry and the compiled modules in step with what git tracks. A module counts when git
 * tracks a file under its {@code src/main/java}.
 */
public final class GateRules {

    /** The image build's list: a Dockerfile and its build context per line, or the Dockerfile and an exemption. */
    public static final String DOCKER_IMAGES = ".github/gates/docker-images.txt";

    /** The format check's list: a module per line, covered, exempt, or on the baseline. */
    public static final String FORMAT_MODULES = ".github/gates/format-modules.txt";

    static final String SPRING_BOOT_APPLICATION = "org.springframework.boot.autoconfigure.SpringBootApplication";
    static final String DOCUMENT_TEST = "OpenApiDocumentTest";
    static final String AUDIT_EVENT_TEST_SUFFIX = "AuditEventTest";

    private static final String MAIN_SOURCES = "/src/main/java/";

    private GateRules() {}

    /**
     * Finds the modules that have production sources.
     *
     * @param trackedFiles slash-separated paths git tracks, relative to the repository root
     * @return each path that holds a tracked file under {@code src/main/java}, sorted
     */
    public static Set<String> sourceModules(Collection<String> trackedFiles) {
        Set<String> modules = new TreeSet<>();
        for (String file : trackedFiles) {
            int sources = file.indexOf(MAIN_SOURCES);
            if (sources > 0) {
                modules.add(file.substring(0, sources));
            }
        }
        return modules;
    }

    /**
     * Every module that declares a {@code @SpringBootApplication} is in {@code api-modules.properties}.
     * {@code controller-module-is-registered} only sees modules with a controller, which a gateway, a protocol
     * server or a batch job does not have.
     *
     * @param registry the parsed registry
     * @param modules module path mapped to that module's imported main classes
     * @return one violation per unregistered module that declares an application class
     */
    public static List<String> bootModulesAreRegistered(ModuleRegistry registry, Map<String, JavaClasses> modules) {
        List<String> violations = new ArrayList<>();
        modules.forEach((module, classes) -> {
            if (registry.contains(module)) {
                return;
            }
            Optional<JavaClass> application = classes.stream().filter(type -> type.isAnnotatedWith(SPRING_BOOT_APPLICATION)).findFirst();
            application.ifPresent(type -> violations.add(
                module + " declares @SpringBootApplication " + type.getSimpleName() + " but is not in api-modules.properties"
                    + " (add it as documented, or as internal with a reason)"
            ));
        });
        return violations;
    }

    /**
     * Every tracked Dockerfile is built by the image workflow or exempt from it, and every listed Dockerfile is
     * tracked.
     *
     * @param dockerfiles the Dockerfiles git tracks
     * @param images the image build's gate list
     * @return one violation per unlisted, misdeclared or stale entry
     */
    public static List<String> dockerfilesAreBuiltOrExempt(Collection<String> dockerfiles, GateList images) {
        List<String> violations = new ArrayList<>();
        for (String dockerfile : dockerfiles) {
            Optional<GateList.Entry> entry = images.entry(dockerfile);
            if (entry.isEmpty()) {
                violations.add(dockerfile + " is neither built nor exempt in " + images.name() + " (add it with its build context, or as exempt: <reason>)");
            } else if (entry.get().status() == GateList.Status.BASELINE) {
                violations.add(dockerfile + " is on a baseline in " + images.name() + ", which the image build does not have (build it, or exempt it with a reason)");
            } else if (entry.get().status() == GateList.Status.COVERED && entry.get().detail().isEmpty()) {
                violations.add(dockerfile + " names no build context in " + images.name());
            }
        }
        violations.addAll(staleEntries(images, dockerfiles, "a Dockerfile git tracks"));
        return violations;
    }

    /**
     * Every module with sources is in the format check, on its baseline, or exempt, and every listed module has
     * sources.
     *
     * @param sourceModules the modules with tracked production sources
     * @param format the format check's gate list
     * @return one violation per unlisted or stale module
     */
    public static List<String> sourceModulesAreFormatGated(Collection<String> sourceModules, GateList format) {
        List<String> violations = new ArrayList<>();
        for (String module : sourceModules) {
            if (format.entry(module).isEmpty()) {
                violations.add(module + " is in neither the format check nor its baseline in " + format.name()
                    + " (list it, as baseline if spotless:check does not pass yet)");
            }
        }
        violations.addAll(staleEntries(format, sourceModules, "a module with sources"));
        return violations;
    }

    /**
     * Every module the registry marks documented has a test class named {@code OpenApiDocumentTest} and one whose
     * name ends in {@code AuditEventTest}. The swagger rules check annotations; those tests check the served
     * document and the audit labels.
     *
     * @param registry the parsed registry
     * @param testModules module path mapped to that module's imported test classes
     * @return one violation per missing test
     */
    public static List<String> documentedModulesHaveContractTests(ModuleRegistry registry, Map<String, JavaClasses> testModules) {
        List<String> violations = new ArrayList<>();
        for (String module : registry.documentedModules()) {
            JavaClasses tests = testModules.get(module);
            boolean documentTest = tests != null && tests.stream().anyMatch(type -> type.getSimpleName().equals(DOCUMENT_TEST));
            boolean auditTest = tests != null && tests.stream().anyMatch(type -> type.getSimpleName().endsWith(AUDIT_EVENT_TEST_SUFFIX));
            if (!documentTest) {
                violations.add(module + " is documented but has no " + DOCUMENT_TEST);
            }
            if (!auditTest) {
                violations.add(module + " is documented but has no *" + AUDIT_EVENT_TEST_SUFFIX);
            }
        }
        return violations;
    }

    /**
     * Every module with sources was compiled. A module that never reaches {@code target/classes} is invisible to
     * every class rule, which then passes it without reading it.
     *
     * @param sourceModules the modules with tracked production sources
     * @param compiled the modules discovered with a {@code target/classes} directory
     * @return one violation per module with sources that was not compiled
     */
    public static List<String> sourceModulesAreCompiled(Collection<String> sourceModules, Set<String> compiled) {
        List<String> violations = new ArrayList<>();
        for (String module : sourceModules) {
            if (!compiled.contains(module)) {
                violations.add(module + " has sources but was not compiled, so no class rule read it"
                    + " (build the reactor first, or add the module to the root pom's <modules>)");
            }
        }
        return violations;
    }

    private static List<String> staleEntries(GateList list, Collection<String> known, String kind) {
        List<String> violations = new ArrayList<>();
        for (GateList.Entry entry : list.entries()) {
            if (!known.contains(entry.path())) {
                violations.add(list.name() + " lists " + entry.path() + ", which is not " + kind + " (stale entry?)");
            }
        }
        return violations;
    }
}
