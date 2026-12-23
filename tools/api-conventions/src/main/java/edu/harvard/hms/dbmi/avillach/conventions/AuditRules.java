package edu.harvard.hms.dbmi.avillach.conventions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaEnumConstant;
import com.tngtech.archunit.core.domain.JavaMethod;

/**
 * The audit logging rules, as pure functions over imported classes. A service that audits its requests
 * reads the event type and action from {@code @AuditEvent} on the handler that served the request. A
 * handler without the annotation still gets logged, but with event type {@code UNLABELED}, so its entries
 * cannot be told apart from any other unlabeled request.
 */
public final class AuditRules {

    public static final String AUDIT_EVENT = "edu.harvard.dbmi.avillach.logging.AuditEvent";
    public static final String INTERNAL_ACTION_PREFIX = "internal_";

    /**
     * Gateway label table actions that no Spring handler serves, each with the reason. {@code mcp.request} labels
     * {@code POST /mcp}, which pic-sure-mcp answers with MCP tool calls rather than a controller.
     */
    public static final Map<String, String> TABLE_ACTIONS_WITHOUT_HANDLER =
        Map.of("mcp.request", "pic-sure-mcp serves MCP tools on POST /mcp, not Spring handlers");

    private static final String INTERNAL_SEGMENT = "internal";
    private static final String PATH_VARIABLE_SAMPLE = "abc-123";
    private static final Map<String, String> MAPPING_VERBS = Map.of(
        "org.springframework.web.bind.annotation.GetMapping", "GET",
        "org.springframework.web.bind.annotation.PostMapping", "POST",
        "org.springframework.web.bind.annotation.PutMapping", "PUT",
        "org.springframework.web.bind.annotation.DeleteMapping", "DELETE",
        "org.springframework.web.bind.annotation.PatchMapping", "PATCH"
    );

    private AuditRules() {}

    /**
     * {@code handler-has-audit-event}: every handler in the module carries {@code @AuditEvent}. There is no
     * exemption, so a module where no handler carries it fails once per handler rather than being skipped. The
     * rule keys on the annotation rather than on an interceptor in the same module, because hpds declares its
     * handlers in one module and reads the annotation from an interceptor in another.
     *
     * @param module the module path, used in the violation text
     * @param classes that module's imported classes
     * @return one violation per handler missing the annotation, empty when every handler carries it
     */
    public static List<String> auditEventOnEveryHandler(String module, JavaClasses classes) {
        List<String> violations = new ArrayList<>();
        for (JavaClass controller : Controllers.of(classes)) {
            for (JavaMethod handler : Controllers.handlerMethods(controller)) {
                if (!Annotations.has(handler, AUDIT_EVENT)) {
                    violations.add(
                        SwaggerRules.at(module, controller, handler.getName())
                            + " has no @AuditEvent, so it is audited as UNLABELED"
                    );
                }
            }
        }
        return violations;
    }

    /**
     * {@code internal-handlers-use-internal-audit-action}: a handler that maps a path with {@code internal} as a
     * whole segment carries an {@code @AuditEvent} action that starts with {@code internal_}, and no other handler
     * does. The paths are the ones {@link RoutingRules#mappedPaths} reads, so a class-level {@code /internal/queries}
     * marks every handler of that class. A segment such as {@code internals} or {@code {internal}} does not count.
     * A handler that maps both an internal path and a path with no such segment fails whichever action it carries,
     * because one action cannot name both.
     *
     * <p>Internal endpoints are called by other services, never through the gateway, and the prefix lets an audit
     * search tell those calls from client calls by action alone. The rule checks the prefix only, not the rest of
     * the action. A handler with no {@code @AuditEvent} is skipped, because {@code handler-has-audit-event} already
     * reports it.
     *
     * @param module the module path, used in the violation text
     * @param classes that module's imported classes
     * @return one violation per internal handler whose action lacks the prefix, and one per handler whose action
     *     carries the prefix while it maps a path with no internal segment
     */
    public static List<String> internalHandlersUseInternalAuditAction(String module, JavaClasses classes) {
        List<String> violations = new ArrayList<>();
        for (JavaClass controller : Controllers.of(classes)) {
            for (JavaMethod handler : Controllers.handlerMethods(controller)) {
                Optional<String> action = Annotations.get(handler, AUDIT_EVENT).flatMap(event -> Annotations.string(event, "action"));
                if (action.isEmpty()) {
                    continue;
                }
                List<String> paths = RoutingRules.mappedPaths(controller, handler);
                List<String> internalPaths = paths.stream().filter(AuditRules::hasInternalSegment).toList();
                List<String> otherPaths = paths.stream().filter(path -> !hasInternalSegment(path)).toList();
                boolean prefixed = action.get().startsWith(INTERNAL_ACTION_PREFIX);
                String at = SwaggerRules.at(module, controller, handler.getName());
                if (!prefixed && !internalPaths.isEmpty()) {
                    violations.add(
                        at + " maps " + internalPaths + " under an internal path segment, so its @AuditEvent action '" + action.get()
                            + "' must start with '" + INTERNAL_ACTION_PREFIX + "'"
                    );
                }
                if (prefixed && !otherPaths.isEmpty()) {
                    violations.add(
                        at + " has @AuditEvent action '" + action.get() + "' but maps " + otherPaths + " with no internal path segment"
                    );
                }
            }
        }
        return violations;
    }

    /**
     * {@code gateway-audit-table-matches-handler-labels}: for a module the registry marks {@code gateway-labelled}, the
     * gateway's event is the only audit record of a request, so the gateway's label table must give each handler's own
     * {@code @AuditEvent} label. For every handler with an {@code @AuditEvent}, every verb it answers, and every path it
     * maps with no {@code internal} segment, the public path is the module's servlet context path followed by the mapped
     * path, with each path variable replaced by a sample segment. The rule requires that the named gateway route exists,
     * forwards that path, and carries no {@code StripPrefix}; that the gateway does not drop the path's event; and that the
     * first matching table entry for the path and verb carries exactly the handler's type and action. In reverse, every
     * table entry must be the first match for at least one such handler, unless its action is listed in
     * {@link #TABLE_ACTIONS_WITHOUT_HANDLER}, so a stale or shadowed entry fails too.
     *
     * <p>Internal paths are left out because the gateway refuses to route them. A handler with no {@code @AuditEvent} is
     * left to {@code handler-has-audit-event}, and a {@code @RequestMapping} handler that names no verb to
     * {@code request-mapping-names-method}. Paths are read as {@link RoutingRules#mappedPaths} reads them.
     *
     * @param modules every module marked {@code gateway-labelled}, with its classes, route id and context path
     * @param gateway the gateway's shipped audit configuration
     * @return one violation per handler path the table mislabels, drops or cannot reach, and one per table entry that
     *     labels no handler
     */
    public static List<String> gatewayAuditTableMatchesHandlerLabels(List<GatewayLabelledModule> modules, GatewayAuditTable gateway) {
        List<String> violations = new ArrayList<>();
        Set<Integer> usedEntries = new HashSet<>();
        for (GatewayLabelledModule module : modules) {
            GatewayAuditTable.ProxyRoute route = gateway.proxyRoutes().get(module.routeId());
            if (route == null) {
                violations.add(module.module() + " is gateway-labelled through route '" + module.routeId() + "', which the gateway does not declare");
                continue;
            }
            if (route.stripsPrefix()) {
                violations.add(module.module() + " is gateway-labelled through route '" + module.routeId()
                    + "', which strips a prefix, so the gateway labels a path the module never maps");
                continue;
            }
            for (JavaClass controller : Controllers.of(module.classes())) {
                for (JavaMethod handler : Controllers.handlerMethods(controller)) {
                    Optional<JavaAnnotation<?>> event = Annotations.get(handler, AUDIT_EVENT);
                    if (event.isEmpty()) {
                        continue;
                    }
                    String declared = Annotations.string(event.get(), "type").orElse("") + "/" + Annotations.string(event.get(), "action").orElse("");
                    String at = SwaggerRules.at(module.module(), controller, handler.getName());
                    for (String mapped : RoutingRules.mappedPaths(controller, handler)) {
                        if (hasInternalSegment(mapped)) {
                            continue;
                        }
                        String path = publicPath(module.contextPath(), mapped);
                        for (String verb : verbs(handler)) {
                            String request = verb + " " + path;
                            if (!route.forwards(path)) {
                                violations.add(at + " serves " + request + ", which gateway route '" + route.id() + "' (" + route.path() + ") does not forward");
                            } else if (gateway.skipsEvent(path, verb)) {
                                violations.add(at + " serves " + request + ", for which the gateway records no audit event");
                            } else {
                                Optional<GatewayAuditTable.Entry> entry = gateway.firstMatch(path, verb);
                                entry.ifPresent(matched -> usedEntries.add(matched.index()));
                                String recorded = entry.map(GatewayAuditTable.Entry::label).orElse("OTHER/" + verb);
                                if (!recorded.equals(declared)) {
                                    violations.add(at + " declares " + declared + " but the gateway records " + request + " as " + recorded
                                        + entry.map(matched -> " from " + matched.describe()).orElse(", because no table entry matches"));
                                }
                            }
                        }
                    }
                }
            }
        }
        for (GatewayAuditTable.Entry entry : gateway.routes()) {
            if (!usedEntries.contains(entry.index()) && !TABLE_ACTIONS_WITHOUT_HANDLER.containsKey(entry.action())) {
                violations.add(GatewayAuditTable.GATEWAY_MODULE + " audit table " + entry.describe()
                    + " is the first match for no handler of a gateway-labelled module");
            }
        }
        return violations;
    }

    private static String publicPath(String contextPath, String mapped) {
        String joined = contextPath + (mapped.isEmpty() || mapped.startsWith("/") || contextPath.endsWith("/") ? "" : "/") + mapped;
        StringBuilder concrete = new StringBuilder();
        int depth = 0;
        for (char next : joined.toCharArray()) {
            if (next == '{' && depth++ == 0) {
                concrete.append(PATH_VARIABLE_SAMPLE);
            } else if (next == '}' && depth > 0) {
                depth--;
            } else if (depth == 0) {
                concrete.append(next);
            }
        }
        return concrete.isEmpty() ? "/" : concrete.toString();
    }

    private static List<String> verbs(JavaMethod handler) {
        List<String> verbs = new ArrayList<>();
        for (JavaAnnotation<?> annotation : handler.getAnnotations()) {
            String name = annotation.getRawType().getName();
            if (MAPPING_VERBS.containsKey(name)) {
                verbs.add(MAPPING_VERBS.get(name));
            } else if (name.equals(RoutingRules.REQUEST_MAPPING) && annotation.getProperties().get("method") instanceof Object[] methods) {
                for (Object method : methods) {
                    verbs.add(method instanceof JavaEnumConstant constant ? constant.name() : String.valueOf(method));
                }
            }
        }
        return verbs;
    }

    /**
     * A module whose requests only the gateway audits.
     *
     * @param module the module path relative to the reactor root
     * @param classes the module's imported classes
     * @param routeId the id of the gateway route that forwards its public paths
     * @param contextPath its {@code server.servlet.context-path}, empty when unset
     */
    public record GatewayLabelledModule(String module, JavaClasses classes, String routeId, String contextPath) {}

    private static boolean hasInternalSegment(String path) {
        return List.of(path.split("/")).contains(INTERNAL_SEGMENT);
    }
}
