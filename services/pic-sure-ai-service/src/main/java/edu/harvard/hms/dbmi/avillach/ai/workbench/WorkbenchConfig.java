package edu.harvard.hms.dbmi.avillach.ai.workbench;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Until {@code sbx-runner} provides a real {@link AnalysisWorkbench}, a workbench that is switched on says plainly that it is not there.
 */
@Configuration
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
class WorkbenchConfig {

    @Bean
    @ConditionalOnMissingBean(AnalysisWorkbench.class)
    AnalysisWorkbench unavailableWorkbench() {
        return new AnalysisWorkbench() {
            private static final String MESSAGE = "The analysis workbench is not available in this deployment.";

            @Override
            public CellResult run(String owner, String conversationId, String code, java.time.Duration timeout, int maxKernelsPerOwner) {
                throw new WorkbenchException(MESSAGE);
            }

            @Override
            public DataSchema schema(String owner) {
                throw new WorkbenchException(MESSAGE);
            }

            @Override
            public void close(String owner) {}

            @Override
            public void resetKernel(String owner, String conversationId) {}

            @Override
            public void closeAll() {}
        };
    }
}
