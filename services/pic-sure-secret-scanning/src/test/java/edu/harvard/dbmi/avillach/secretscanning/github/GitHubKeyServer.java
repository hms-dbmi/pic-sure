package edu.harvard.dbmi.avillach.secretscanning.github;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/** A WireMock stand-in for GitHub's key endpoint: register {@link #wireMock()} as an extension and stub {@link #KEYS_PATH} on it. */
public final class GitHubKeyServer {

    public static final String KEYS_PATH = "/meta/public_keys/secret_scanning";
    static final Duration KEY_CACHE_TTL = Duration.ofHours(1);

    private GitHubKeyServer() {}

    /** Plain HTTP/2 is off because the JDK's HTTP client and WireMock disagree about the h2c upgrade. */
    public static WireMockExtension wireMock() {
        return WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true))
            .build();
    }

    /** The key cache as the service builds it, pointed at this server, without a Spring context. */
    static GitHubSigningKeys signingKeys(WireMockExtension server, String token, Clock clock) {
        var gitHub = new SecretScanningProperties.GitHub(URI.create(server.url(KEYS_PATH)), token, KEY_CACHE_TTL);
        var properties = new SecretScanningProperties(gitHub, null, null, Map.of(), null, List.of(), null, false, null, "", "", "");
        return new GitHubSigningKeys(properties, RestClient.builder(), clock);
    }
}
