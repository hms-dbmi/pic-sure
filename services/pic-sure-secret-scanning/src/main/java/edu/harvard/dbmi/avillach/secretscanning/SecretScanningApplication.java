package edu.harvard.dbmi.avillach.secretscanning;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(SecretScanningProperties.class)
public class SecretScanningApplication {

    public static void main(String[] args) {
        SpringApplication.run(SecretScanningApplication.class, args);
    }
}
