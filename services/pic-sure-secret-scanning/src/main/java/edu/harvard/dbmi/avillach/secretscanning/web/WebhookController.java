package edu.harvard.dbmi.avillach.secretscanning.web;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSignatureVerifier;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Invalid;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.KeysUnavailable;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Verified;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.UUID;

/**
 * Receives GitHub's secret scanning deliveries. The gateway forwards {@code POST /secret-scanning} here as {@code POST /}. The signature is
 * checked against the body exactly as it arrived before anything reads the body, and only a verified body is parsed and handed to the
 * {@link MatchHandler}.
 */
@RestController
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final GitHubSignatureVerifier verifier;
    private final MatchHandler matchHandler;

    WebhookController(GitHubSignatureVerifier verifier, MatchHandler matchHandler) {
        this.verifier = verifier;
        this.matchHandler = matchHandler;
    }

    /**
     * Answers 401 for a bad or missing signature, 503 when GitHub's keys can't be consulted, 400 for a verified body that isn't a JSON
     * array of objects, and otherwise the handler's status. The body is read from the servlet stream, because Spring rebuilds a
     * form-encoded body from its parameters.
     */
    @AuditEvent(type = "OTHER", action = "secret-scanning.webhook")
    @PostMapping("/")
    public ResponseEntity<Void> receive(
        HttpServletRequest request, @RequestHeader(name = "Github-Public-Key-Identifier", required = false) String keyIdentifier,
        @RequestHeader(name = "Github-Public-Key-Signature", required = false) String signature
    ) throws IOException {
        String requestId = UUID.randomUUID().toString();
        byte[] rawBody = request.getInputStream().readAllBytes();
        return switch (verifier.verify(rawBody, keyIdentifier, signature)) {
            case Invalid invalid -> rejected(requestId, HttpStatus.UNAUTHORIZED, "invalid signature " + invalid.reason());
            case KeysUnavailable unavailable -> rejected(requestId, HttpStatus.SERVICE_UNAVAILABLE, "signing keys unavailable");
            case Verified verified -> ParsedDelivery.parse(rawBody).map(parsed -> handled(requestId, parsed))
                .orElseGet(() -> rejected(requestId, HttpStatus.BAD_REQUEST, "signed body is not a JSON array of objects"));
        };
    }

    private ResponseEntity<Void> handled(String requestId, ParsedDelivery parsed) {
        HttpStatus status = matchHandler.handle(requestId, parsed.matches());
        log.atLevel(level(status)).log(
            "Secret scanning request {} answered {}, handled: {} matches, {} skipped", requestId, status.value(), parsed.matches().size(),
            parsed.skipped()
        );
        return ResponseEntity.status(status).build();
    }

    private static ResponseEntity<Void> rejected(String requestId, HttpStatus status, String outcome) {
        log.atLevel(level(status)).log("Secret scanning request {} answered {}, {}", requestId, status.value(), outcome);
        return ResponseEntity.status(status).build();
    }

    private static Level level(HttpStatus status) {
        if (status.is2xxSuccessful()) {
            return Level.INFO;
        }
        return status == HttpStatus.UNAUTHORIZED ? Level.WARN : Level.ERROR;
    }
}
