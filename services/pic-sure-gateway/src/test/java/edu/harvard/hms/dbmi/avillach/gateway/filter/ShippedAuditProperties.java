package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Binds {@code picsure.gateway.audit} from the shipped {@code application.yml} without a Spring context, so tests that build the audit
 * filter by hand use the same label table the gateway starts with.
 */
public final class ShippedAuditProperties {

    private ShippedAuditProperties() {}

    /**
     * @return the shipped audit properties
     * @throws UncheckedIOException when {@code application.yml} cannot be read
     */
    public static AuditProperties load() {
        StandardEnvironment environment = new StandardEnvironment();
        try {
            new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Binder(ConfigurationPropertySources.get(environment)).bind("picsure.gateway.audit", AuditProperties.class)
            .orElseThrow(() -> new IllegalStateException("application.yml has no picsure.gateway.audit block"));
    }

    /** @return the audit filter configuration built from the shipped properties */
    public static AuditFilterConfig config() {
        return new AuditFilterConfig(load());
    }
}
