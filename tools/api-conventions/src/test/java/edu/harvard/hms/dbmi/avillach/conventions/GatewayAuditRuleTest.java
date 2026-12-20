package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayAuditRuleTest {

    private static final JavaClasses THINGS =
        new ClassFileImporter().importPackages("edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.gateway");

    private static final String GATEWAY = """
        spring:
          cloud:
            gateway:
              server:
                webmvc:
                  routes:
                    - id: svc
                      uri: ${SVC_URL:http://svc}
                      predicates:
                        - Path=/svc/**
                    - id: stripped
                      predicates:
                        - Path=/stripped/**
                      filters:
                        - StripPrefix=1
        picsure:
          gateway:
            audit:
              skip-contains: [/info/]
              routes:
                - pattern: '^/svc/things$'
                  method: GET
                  event-type: OTHER
                  action: thing.list
                - pattern: '^/svc/things/[^/]+$'
                  method: post
                  event-type: OTHER
                  action: thing.wrong
                - pattern: '^/svc/things/legacy$'
                  method: PUT
                  event-type: ADMIN
                  action: thing.legacy
                - pattern: '^/svc/things$'
                  event-type: OTHER
                  action: thing.shadowed
                - pattern: '^/mcp$'
                  method: POST
                  event-type: OTHER
                  action: mcp.request
        """;

    private static GatewayAuditTable gateway() {
        return GatewayAuditTable.parse(new StringReader(GATEWAY));
    }

    private static List<String> check(String route, String contextPath) {
        return AuditRules.gatewayAuditTableMatchesHandlerLabels(
            List.of(new AuditRules.GatewayLabelledModule("svc", THINGS, route, contextPath)), gateway()
        );
    }

    @Test
    void flagsMislabelledUnmatchedAndSkippedHandlersAndEntriesThatLabelNoHandler() {
        assertEquals(
            List.of(
                "services/pic-sure-gateway audit table entry 3 (any method ^/svc/things$ -> OTHER/thing.shadowed) is the first match for no "
                    + "handler of a gateway-labelled module",
                "svc :: ThingController#delete declares ADMIN/thing.delete but the gateway records DELETE /svc/things/abc-123 as OTHER/DELETE, "
                    + "because no table entry matches",
                "svc :: ThingController#info serves GET /svc/things/info/details, for which the gateway records no audit event",
                "svc :: ThingController#modify declares ADMIN/thing.modify but the gateway records POST /svc/things/abc-123 as OTHER/thing.wrong "
                    + "from entry 1 (POST ^/svc/things/[^/]+$ -> OTHER/thing.wrong)"
            ),
            check("svc", "/svc").stream().sorted().toList()
        );
    }

    @Test
    void flagsHandlersTheNamedRouteDoesNotForward() {
        List<String> violations = check("svc", "");

        assertTrue(violations.contains("svc :: ThingController#list serves GET /things, which gateway route 'svc' (/svc/**) does not forward"),
            violations.toString());
        assertTrue(violations.stream().noneMatch(v -> v.contains("internalRead") || v.contains("unlabelled")), violations.toString());
    }

    @Test
    void flagsARouteTheGatewayDoesNotDeclare() {
        assertTrue(check("missing", "/svc").contains("svc is gateway-labelled through route 'missing', which the gateway does not declare"));
    }

    @Test
    void flagsARouteThatStripsAPrefix() {
        assertTrue(check("stripped", "/svc").stream().anyMatch(v -> v.startsWith("svc is gateway-labelled through route 'stripped', which strips a prefix")));
    }

    @Test
    void exemptsTheMcpEntryWhenNoModuleIsGatewayLabelled() {
        List<String> violations = AuditRules.gatewayAuditTableMatchesHandlerLabels(List.of(), gateway());

        assertEquals(4, violations.size(), violations.toString());
        assertTrue(violations.stream().noneMatch(v -> v.contains("mcp.request")), violations.toString());
    }

    @Test
    void parsesTheTableTheWayTheGatewayMatchesIt() {
        GatewayAuditTable table = gateway();

        assertEquals("OTHER/thing.list", table.firstMatch("/svc/things", "GET").orElseThrow().label());
        assertEquals("OTHER/thing.shadowed", table.firstMatch("/svc/things", "DELETE").orElseThrow().label());
        assertEquals("OTHER/thing.wrong", table.firstMatch("/svc/things/abc", "POST").orElseThrow().label());
        assertFalse(table.firstMatch("/svc/things/abc/", "POST").isPresent());
        assertTrue(table.skipsEvent("/svc/info/x", "GET"));
        assertTrue(table.skipsEvent("/svc/system/status", "GET"));
        assertTrue(table.skipsEvent("/svc/things", "OPTIONS"));
        assertFalse(table.skipsEvent("/svc/things", "GET"));
        assertTrue(table.proxyRoutes().get("svc").forwards("/svc"));
        assertFalse(table.proxyRoutes().get("svc").forwards("/svcx/things"));
        assertTrue(table.proxyRoutes().get("stripped").stripsPrefix());
    }

    @Test
    void readsTheServletContextPath() {
        assertEquals("/operations", GatewayAuditTable.contextPath(new StringReader("server:\n  servlet:\n    context-path: /operations\n")));
        assertEquals("", GatewayAuditTable.contextPath(new StringReader("server:\n  port: 8080\n")));
        assertEquals("", GatewayAuditTable.contextPath(new StringReader("")));
    }

    @Test
    void readsTheShippedGatewayTable() {
        GatewayAuditTable shipped = GatewayAuditTable.load(Path.of(System.getProperty("reactor.root")));

        assertEquals("OTHER/mcp.request", shipped.firstMatch("/mcp", "POST").orElseThrow().label());
        assertTrue(shipped.proxyRoutes().containsKey("operations"), shipped.proxyRoutes().toString());
    }
}
