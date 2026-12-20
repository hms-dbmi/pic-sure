package edu.harvard.hms.dbmi.avillach.openapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;
import org.mockito.Mockito;

/** Pins what {@link ErrorBodyAssertions} rejects in an error body and which configuration values it collects. */
class ErrorBodyAssertionsTest {

    private static final String FIXED_BODY = "{\"errorType\":\"upstream_unavailable\",\"message\":\"HPDS call failed\",\"requestId\":null}";

    @Test
    void errorBodyNamingAnUpstreamUrlIsRejected() {
        String body = "{\"message\":\"HPDS call failed: http://hpds:8080/PIC-SURE/v3/query\"}";

        assertThatThrownBy(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(502, body, Set.of())).isInstanceOf(AssertionError.class)
            .hasMessageContaining("a URL");
    }

    @Test
    void errorBodyNamingAnExceptionClassIsRejected() {
        String body = "{\"message\":\"failed: java.net.ConnectException: Connection refused\"}";

        assertThatThrownBy(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(504, body, Set.of())).isInstanceOf(AssertionError.class)
            .hasMessageContaining("java.net.ConnectException");
    }

    @Test
    void errorBodyRepeatingAConfiguredValueIsRejected() {
        String body = "{\"message\":\"could not reach hpds-internal.example:8080\"}";

        assertThatThrownBy(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(502, body, Set.of("hpds-internal.example")))
            .isInstanceOf(AssertionError.class).hasMessageContaining("hpds-internal.example");
    }

    @Test
    void errorBodyWithFixedTextPasses() {
        assertThatCode(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(502, FIXED_BODY, Set.of("hpds-internal.example")))
            .doesNotThrowAnyException();
    }

    @Test
    void successBodyIsNotChecked() {
        String body = "{\"url\":\"https://example.org/signed\"}";

        assertThatCode(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(200, body, Set.of())).doesNotThrowAnyException();
    }

    @Test
    void sentenceEndingInAWordIsNotTakenForAClassName() {
        String body = "{\"message\":\"Ask the admin at the org. Then retry\"}";

        assertThatCode(() -> ErrorBodyAssertions.assertHidesUpstreamDetail(400, body, Set.of())).doesNotThrowAnyException();
    }

    @Test
    void sensitiveValuesComeFromKeysEndingInAnAddressOrCredentialWord() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "hpds.auth-url", "http://hpds:8080/PIC-SURE", "psama.host", "psama-internal", "picsure.service-token",
                    "a-long-service-token", "datasource.password", "short", "query.page-size", "100000000"
                )
            )
        );

        assertThat(ErrorBodyAssertions.sensitiveValues(environment))
            .containsExactlyInAnyOrder("http://hpds:8080/PIC-SURE", "psama-internal", "a-long-service-token");
    }

    @Test
    void matcherReadsTheResponse() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of("hpds.auth-url", "hpds-internal.example")));
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(502);
        response.getWriter().write("{\"message\":\"no answer from hpds-internal.example\"}");
        MvcResult result = Mockito.mock(MvcResult.class);
        Mockito.when(result.getResponse()).thenReturn(response);

        assertThatThrownBy(() -> ErrorBodyAssertions.hidesUpstreamDetail(environment).match(result)).isInstanceOf(AssertionError.class)
            .hasMessageContaining("hpds-internal.example");
    }
}
