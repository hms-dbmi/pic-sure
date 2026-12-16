package edu.harvard.dbmi.avillach.secretscanning;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.time.Clock;

@SpringBootApplication
@EnableConfigurationProperties(SecretScanningProperties.class)
public class SecretScanningApplication {

    public static void main(String[] args) {
        SpringApplication.run(SecretScanningApplication.class, args);
    }

    /** The service's source of time, a bean so tests can replace it. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
