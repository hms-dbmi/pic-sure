package edu.harvard.dbmi.avillach.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import edu.harvard.dbmi.avillach.logging.config.LoggingProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * Proves {@code NIH_ICO} and {@code CADR_NAME} bind through the placeholders in application.yml and reach the audit record of a request
 * that carries no token.
 */
@SpringBootTest(
    webEnvironment = RANDOM_PORT,
    properties = {"picsure.logging.api-key=integration-test-key", "NIH_ICO=NHLBI", "CADR_NAME=BDC - BioData Catalyst"}
)
class ConfiguredCadrFieldsIntegrationTest {

    private static final String API_KEY = "integration-test-key";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private LoggingProperties properties;

    private ListAppender<ILoggingEvent> listAppender;
    private Logger auditLogger;

    @BeforeEach
    void setUp() {
        auditLogger = (Logger) LoggerFactory.getLogger("AUDIT");
        listAppender = new ListAppender<>();
        listAppender.start();
        auditLogger.addAppender(listAppender);
    }

    @AfterEach
    void tearDown() {
        auditLogger.detachAppender(listAppender);
    }

    @Test
    void environmentVariablesBindToProperties() {
        assertThat(properties.nihIco()).isEqualTo("NHLBI");
        assertThat(properties.cadrName()).isEqualTo("BDC - BioData Catalyst");
    }

    @Test
    void configuredCadrFieldsAppearInLogWithoutToken() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", API_KEY);

        ResponseEntity<String> response =
            rest.exchange("/audit", HttpMethod.POST, new HttpEntity<>("{\"event_type\":\"QUERY\"}", headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(listAppender.list).hasSize(1);
        String message = listAppender.list.get(0).getFormattedMessage();
        assertThat(message).contains("logged_in=false", "nih_ico=NHLBI", "cadr_name=BDC - BioData Catalyst");
    }
}
