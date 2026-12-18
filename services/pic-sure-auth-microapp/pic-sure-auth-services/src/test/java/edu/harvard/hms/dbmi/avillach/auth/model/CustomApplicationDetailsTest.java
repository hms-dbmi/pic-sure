package edu.harvard.hms.dbmi.avillach.auth.model;

import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.core.GrantedAuthority;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code LEAKED_TOKEN_REVOKER} lets its holder revoke any API key, so exactly one application may hold it: the one named by
 * {@code secret.scanning.application.name}.
 */
class CustomApplicationDetailsTest {

    @Test
    void theSecretScanningApplicationHoldsLeakedTokenRevoker() {
        CustomApplicationDetails details = new CustomApplicationDetails(application("SECRET_SCANNING"), "SECRET_SCANNING");

        assertEquals(List.of("LEAKED_TOKEN_REVOKER"), authorities(details));
        assertTrue(details.isLeakedTokenRevoker());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PIC-SURE", "secret_scanning", "SECRET_SCANNING ", "SECRET_SCANNING_2"})
    void anyOtherApplicationHoldsNothing(String name) {
        CustomApplicationDetails details = new CustomApplicationDetails(application(name), "SECRET_SCANNING");

        assertEquals(List.of(), authorities(details));
        assertFalse(details.isLeakedTokenRevoker());
    }

    /**
     * An unset name must not match an application whose own name is missing or blank.
     */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void aBlankSettingGrantsItToNoApplication(String configuredName) {
        CustomApplicationDetails details = new CustomApplicationDetails(application(configuredName), configuredName);

        assertEquals(List.of(), authorities(details));
    }

    @Test
    void theOneArgumentConstructorHoldsNothing() {
        assertEquals(List.of(), authorities(new CustomApplicationDetails(application("SECRET_SCANNING"))));
    }

    private static List<String> authorities(CustomApplicationDetails details) {
        return details.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }

    private static Application application(String name) {
        Application application = new Application();
        application.setName(name);
        return application;
    }
}
