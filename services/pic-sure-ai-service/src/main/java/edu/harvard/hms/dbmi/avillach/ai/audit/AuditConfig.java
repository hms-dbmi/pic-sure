package edu.harvard.hms.dbmi.avillach.ai.audit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingClientFactory;

/** Wires the workbench's audit events to the logging service. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
class AuditConfig {

    /** Configured from {@code LOGGING_SERVICE_URL} and {@code LOGGING_API_KEY}; with either unset it sends nothing and says so at start. */
    @Bean(destroyMethod = "close")
    LoggingClient aiLoggingClient() {
        return LoggingClientFactory.create("ai-service");
    }

    @Bean
    WorkbenchAudit workbenchAudit(LoggingClient aiLoggingClient) {
        return new WorkbenchAudit(aiLoggingClient);
    }
}
