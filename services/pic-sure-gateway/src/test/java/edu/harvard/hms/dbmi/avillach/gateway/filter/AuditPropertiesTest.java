package edu.harvard.hms.dbmi.avillach.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Pins how a {@code picsure.gateway.audit} entry is validated and how the shipped table labels operations requests. */
class AuditPropertiesTest {

    @Test
    void anEmptyTableStopsStartup() {
        assertThatThrownBy(() -> new AuditProperties(List.of(), List.of())).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("OTHER");
    }

    @Test
    void anEntryWithoutAnActionOrWithABadPatternStopsStartup() {
        assertThatThrownBy(() -> new AuditProperties.Route("^/x$", "GET", "ADMIN", " ")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("action");
        assertThatThrownBy(() -> new AuditProperties.Route("^/x($", "GET", "ADMIN", "x.read")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBlankMethodMatchesAnyMethodAndALowerCaseOneIsNormalised() {
        AuditProperties properties = new AuditProperties(
            List.of(
                new AuditProperties.Route("^/a$", " ", "OTHER", "a.any"), new AuditProperties.Route("^/b$", "patch", "ADMIN", "b.modify")
            ), null
        );

        assertThat(properties.table().match("/a", "DELETE")).get().extracting(route -> route.getAction()).isEqualTo("a.any");
        assertThat(properties.table().match("/b", "PATCH")).get().extracting(route -> route.getAction()).isEqualTo("b.modify");
        assertThat(properties.skipContains()).isEmpty();
    }

    @Test
    void theShippedTableLabelsAnAdminConfigurationChange() {
        var route = ShippedAuditProperties.load().table().match("/operations/configuration/admin/abc-123", "PATCH");

        assertThat(route).get().extracting(r -> r.getEventType() + "/" + r.getAction()).isEqualTo("ADMIN/configuration.modify");
    }
}
