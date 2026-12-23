package edu.harvard.hms.dbmi.avillach.auth.exceptions;

import edu.harvard.hms.dbmi.avillach.auth.enums.ApiKeyType;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureExceptionAdvice;
import edu.harvard.hms.dbmi.avillach.openapi.ErrorBodyAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    public void testTypeMismatchIs400NotServerError() throws Exception {
        MethodArgumentTypeMismatchException ex =
            new MethodArgumentTypeMismatchException("not-a-type", ApiKeyType.class, "keyType", null, null);

        ResponseEntity<?> response = handler.handleException(ex, request());

        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    public void testTypeMismatchNamesTheParameterWithoutEchoingValue() throws Exception {
        MethodArgumentTypeMismatchException ex =
            new MethodArgumentTypeMismatchException("not-a-type", ApiKeyType.class, "keyType", null, null);

        String body = String.valueOf(handler.handleException(ex, request()).getBody());

        assertTrue(body.contains("Bad Request"));
        assertTrue(body.contains(PicsureExceptionAdvice.invalidParameter("keyType")));
        assertFalse(body.contains("not-a-type"));
    }

    @Test
    public void testUnreadableBodyIs400WithoutParserDetails() throws Exception {
        HttpMessageNotReadableException ex =
            new HttpMessageNotReadableException("JSON parse error: raw-client-payload", new MockHttpInputMessage(new byte[0]));

        ResponseEntity<?> response = handler.handleException(ex, request());

        assertEquals(400, response.getStatusCode().value());
        assertFalse(String.valueOf(response.getBody()).contains("raw-client-payload"));
    }

    @Test
    public void testRuntimeExceptionIs500WithoutItsMessage() {
        ResponseEntity<?> response = handler.handleRuntime(new IllegalStateException("internal detail"));

        String body = String.valueOf(response.getBody());
        assertEquals(500, response.getStatusCode().value());
        assertTrue(body.contains("Internal Server Error"));
        assertTrue(body.contains(PicsureExceptionAdvice.SERVER_ERROR));
        assertFalse(body.contains("internal detail"));
    }

    @Test
    public void testExternalServiceErrorMirrorsItsStatusWithoutItsText() {
        String idpBody = "{\"error\":\"invalid_client\",\"detail\":\"https://idp.internal.example/oauth2/token rejected client picsure\"}";
        HttpClientErrorException ex = HttpClientErrorException.create(
            "401 Unauthorized: \"" + idpBody + "\"", HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY,
            idpBody.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8
        );

        ResponseEntity<?> response = handler.handleHttpClientError(ex);

        String body = String.valueOf(response.getBody());
        assertEquals(401, response.getStatusCode().value());
        assertTrue(body.contains(GlobalExceptionHandler.EXTERNAL_SERVICE_ERROR));
        assertFalse(body.contains("invalid_client"));
        ErrorBodyAssertions.assertHidesUpstreamDetail(response.getStatusCode().value(), body, Set.of("idp.internal.example"));
    }

    @Test
    public void testExternalServiceServerErrorIsMirroredWithoutItsText() {
        String fenceBody = "upstream proxy at fence.internal.example:8443 is down";
        HttpServerErrorException ex = HttpServerErrorException.create(
            "503 Service Unavailable: \"" + fenceBody + "\"", HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", HttpHeaders.EMPTY,
            fenceBody.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8
        );

        ResponseEntity<?> response = handler.handleHttpClientError(ex);

        String body = String.valueOf(response.getBody());
        assertEquals(503, response.getStatusCode().value());
        assertTrue(body.contains(GlobalExceptionHandler.EXTERNAL_SERVICE_ERROR));
        ErrorBodyAssertions.assertHidesUpstreamDetail(response.getStatusCode().value(), body, Set.of("fence.internal.example"));
    }

    private static ServletWebRequest request() {
        return new ServletWebRequest(new MockHttpServletRequest());
    }
}
