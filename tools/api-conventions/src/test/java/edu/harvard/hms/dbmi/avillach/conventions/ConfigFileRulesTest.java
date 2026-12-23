package edu.harvard.hms.dbmi.avillach.conventions;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fixtures are inline text, not files on disk: a tracked fixture ending in {@code .properties} would be picked
 * up by the reactor run of {@code secretsmanager-urls-have-no-autoreconnect} itself.
 */
class ConfigFileRulesTest {

    @Test
    void flagsAutoReconnectOnASecretsManagerMysqlUrlWithItsPathAndLine() {
        String properties = """
            spring.datasource.driver-class-name=com.amazonaws.secretsmanager.sql.AWSSecretsManagerMySQLDriver
            spring.datasource.url=jdbc-secretsmanager:mysql://${DATASOURCE_URL}/auth?useUnicode=true&autoReconnect=true
            """;

        List<String> violations = ConfigFileRules.secretsManagerUrlsHaveNoAutoReconnect("config/bdc/db.properties", properties);

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.get(0).startsWith("config/bdc/db.properties:2 sets autoReconnect"), violations.get(0));
    }

    @Test
    void flagsAutoReconnectForPoolsAndAnyCaseInYaml() {
        String yaml = """
            spring:
              datasource:
                url: JDBC-SecretsManager:postgresql://db/picsure?AUTORECONNECTFORPOOLS=true
            """;

        List<String> violations = ConfigFileRules.secretsManagerUrlsHaveNoAutoReconnect("application.yml", yaml);

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.get(0).startsWith("application.yml:3 "), violations.get(0));
    }

    @Test
    void passesASecretsManagerUrlWithoutTheFlag() {
        String properties = "spring.datasource.url=jdbc-secretsmanager:mysql://${DATASOURCE_URL}/picsure?serverTimezone=UTC\n";

        assertTrue(ConfigFileRules.secretsManagerUrlsHaveNoAutoReconnect("db.properties", properties).isEmpty());
    }

    @Test
    void leavesAutoReconnectAloneOnAPlainJdbcUrl() {
        String properties = "spring.datasource.url=jdbc:mysql://localhost:3306/auth?autoReconnect=true\n";

        assertTrue(ConfigFileRules.secretsManagerUrlsHaveNoAutoReconnect("db.properties", properties).isEmpty());
    }

    @Test
    void coversPropertiesAndYamlFilesOnly() {
        assertTrue(ConfigFileRules.isConfigFile("services/app/src/main/resources/application-bdc.properties"));
        assertTrue(ConfigFileRules.isConfigFile("services/app/config/application.yml"));
        assertTrue(ConfigFileRules.isConfigFile("docker-compose.YAML"));
        assertFalse(ConfigFileRules.isConfigFile("services/app/Dockerfile"));
        assertFalse(ConfigFileRules.isConfigFile("services/app/.env"));
        assertFalse(ConfigFileRules.isConfigFile("services/app/properties/README.md"));
    }
}
