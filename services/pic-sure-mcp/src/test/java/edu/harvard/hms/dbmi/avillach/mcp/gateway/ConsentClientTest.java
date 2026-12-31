package edu.harvard.hms.dbmi.avillach.mcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/** Covers the lookup of a caller's consents in PSAMA: what it sends, that each login is looked up once, and that a failure never passes. */
class ConsentClientTest {

    private static final String PSAMA = "http://psama.test:8090";
    private static final String CONSENTS = PSAMA + "/auth/user/me/consents";
    private static final CallerHeaders ALICE = new CallerHeaders("Bearer alice", "api-key", "req-1", "203.0.113.7");
    private static final CallerHeaders BOB = new CallerHeaders("Bearer bob", null, "req-2", null);

    private final AtomicLong nanos = new AtomicLong();
    private MockRestServiceServer server;
    private ConsentClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(PSAMA);
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        client = new ConsentClient(builder.build(), nanos::get);
    }

    private static ResponseCreator consents(String json) {
        return withSuccess("{\"uuid\":\"u\",\"userId\":\"i\",\"consents\":" + json + "}", MediaType.APPLICATION_JSON);
    }

    @Test
    void theLookupSendsTheCallersLoginAsAServiceCall() {
        server.expect(requestTo(CONSENTS)).andExpect(method(HttpMethod.GET)).andExpect(header("Authorization", "Bearer alice"))
            .andExpect(header("X-Client-Type", "service")).andExpect(header("X-Request-Id", "req-1"))
            .andExpect(headerDoesNotExist("X-PICSURE-API-Key")).andRespond(consents("[\"phs000007.c1\",\"phs000007.c2\"]"));

        assertThat(client.consents(ALICE)).containsExactlyInAnyOrder("phs000007.c1", "phs000007.c2");
        server.verify();
    }

    @Test
    void oneLoginIsLookedUpOnce() {
        server.expect(once(), requestTo(CONSENTS)).andRespond(consents("[\"phs000007.c1\"]"));

        client.consents(ALICE);

        assertThat(client.consents(ALICE)).containsExactly("phs000007.c1");
        server.verify();
    }

    @Test
    void oneCallersConsentsAreNeverGivenToAnother() {
        server.expect(once(), header("Authorization", "Bearer alice")).andRespond(consents("[\"phs000007.c1\"]"));
        server.expect(once(), header("Authorization", "Bearer bob")).andRespond(consents("[\"phs000200.c1\"]"));

        assertThat(client.consents(ALICE)).containsExactly("phs000007.c1");
        assertThat(client.consents(BOB)).containsExactly("phs000200.c1");
        assertThat(client.consents(ALICE)).containsExactly("phs000007.c1");
        server.verify();
    }

    @Test
    void aLoginIsLookedUpAgainAfterTheCacheExpires() {
        server.expect(times(2), requestTo(CONSENTS)).andRespond(consents("[\"phs000007.c1\"]"));

        client.consents(ALICE);
        nanos.addAndGet(ConsentClient.CACHE_TTL.plus(Duration.ofSeconds(1)).toNanos());
        client.consents(ALICE);

        server.verify();
    }

    @Test
    void aFailedLookupIsAnErrorAndIsNotRemembered() {
        server.expect(once(), requestTo(CONSENTS)).andRespond(withServerError());
        assertThatThrownBy(() -> client.consents(ALICE)).isInstanceOf(ConsentLookupException.class);

        server.reset();
        server.expect(once(), requestTo(CONSENTS)).andRespond(consents("[\"phs000007.c1\"]"));
        assertThat(client.consents(ALICE)).containsExactly("phs000007.c1");
        server.verify();
    }

    @Test
    void anAnswerWithoutAConsentsListIsAnErrorRatherThanNoLimit() {
        server.expect(requestTo(CONSENTS)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.consents(ALICE)).isInstanceOf(ConsentLookupException.class);
    }

    @Test
    void anAnswerWithNoBodyIsAnError() {
        server.expect(requestTo(CONSENTS)).andRespond(withStatus(HttpStatus.FOUND));

        assertThatThrownBy(() -> client.consents(ALICE)).isInstanceOf(ConsentLookupException.class);
    }

    @Test
    void aCallerWithNoLoginIsAnErrorBeforeAnyRequest() {
        assertThatThrownBy(() -> client.consents(new CallerHeaders(" ", null, null, null))).isInstanceOf(ConsentLookupException.class);
        server.verify();
    }
}
