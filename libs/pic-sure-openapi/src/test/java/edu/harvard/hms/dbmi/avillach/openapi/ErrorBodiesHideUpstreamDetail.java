package edu.harvard.hms.dbmi.avillach.openapi;

import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Registers {@link ErrorBodyAssertions#hidesUpstreamDetail(Environment)} as an expectation on every request a test sends through the
 * auto-configured MockMvc. Import it into a {@code @SpringBootTest} with {@code @AutoConfigureMockMvc} to have every error response that
 * test draws checked for upstream URLs, class names and configured secrets, in addition to whatever the test itself expects.
 */
@TestConfiguration(proxyBeanMethods = false)
public class ErrorBodiesHideUpstreamDetail {

    /**
     * Adds the expectation to the MockMvc builder.
     *
     * @param environment the application context's environment, read on every response
     * @return the customizer
     */
    @Bean
    MockMvcBuilderCustomizer errorBodiesHideUpstreamDetail(Environment environment) {
        return builder -> builder.alwaysExpect(ErrorBodyAssertions.hidesUpstreamDetail(environment));
    }
}
