package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.function.BiFunction;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import edu.harvard.hms.dbmi.avillach.ai.chat.TurnResultStore.TurnResult;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

/**
 * The once-per-{@code requestId} rules both chat endpoints share ({@link TurnResultStore}): a repeated request returns the stored reply
 * without calling the model, a reused id for a different message is refused, and the same message under a new id while the first is still
 * being answered is refused. The endpoints differ only in the handler that answers a turn, and in whether a running turn's progress is
 * sent.
 */
final class TurnGate {

    private final TurnResultStore results;
    /** The endpoint's route, such as {@code /chat}: it scopes the stored replies and names where to fetch one. */
    private final String route;

    /** Answers a turn, recording in the {@link TurnProgress} what it has done so far. */
    @FunctionalInterface
    interface ProgressHandler {
        ChatResponse answer(ChatRequest request, CallerContext caller, TurnProgress progress);
    }

    /**
     * @param route the endpoint's route, so a reply stored by one endpoint is never replayed on the other under the same {@code requestId}
     */
    TurnGate(TurnResultStore results, String route) {
        this.results = results;
        this.route = route;
    }

    /**
     * Replies are kept per endpoint: the same {@code requestId} on the other endpoint is a different turn, and its reply is never served.
     */
    private TurnResultStore.Key key(CallerContext caller, String requestId) {
        return keyFor(route, caller.owner(), requestId);
    }

    static TurnResultStore.Key keyFor(String route, String owner, String requestId) {
        return new TurnResultStore.Key(owner, route + ":" + requestId);
    }

    ChatResponse run(ChatRequest request, CallerContext caller, BiFunction<ChatRequest, CallerContext, ChatResponse> handler) {
        return runWithProgress(request, caller, (turn, by, progress) -> handler.apply(turn, by));
    }

    ChatResponse runWithProgress(ChatRequest request, CallerContext caller, ProgressHandler handler) {
        TurnResultStore.Key key = key(caller, request.requestId());
        String fingerprint = RequestFingerprint.of(request);
        TurnProgress progress;
        switch (results.claim(key, fingerprint)) {
            case TurnResultStore.Claim.Existing(TurnResult earlier) -> {
                if (!fingerprint.equals(earlier.fingerprint())) {
                    throw new PicsureException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "request_id_reused",
                        "This requestId was already used for a different message or state. Use a new requestId for a new message."
                    );
                }
                if (earlier.running()) {
                    throw new PicsureException(
                        HttpStatus.CONFLICT, "turn_in_progress",
                        "This message is still being answered. Fetch the reply with GET " + route + "/{requestId}."
                    );
                }
                return earlier.response();
            }
            case TurnResultStore.Claim.Duplicate(String first) -> {
                // The first turn's key is scoped by its route, which may be the other endpoint's: only this endpoint's is worth a pointer.
                String own = route + ":";
                throw new PicsureException(
                    HttpStatus.CONFLICT, "duplicate_in_progress",
                    first.startsWith(own)
                        ? "This same message is already being answered as request " + first.substring(own.length())
                            + ". Fetch the reply with GET " + route + "/" + first.substring(own.length()) + "."
                        : "This same message is already being answered on the other chat endpoint. Try again shortly."
                );
            }
            case TurnResultStore.Claim.Granted(TurnProgress granted) -> progress = granted;
        }
        try {
            ChatResponse response = handler.answer(request, caller, progress);
            if (ToolUseLoopService.FALLBACK_TEXT.equals(response.response())) {
                // A fallback is no answer to replay: the conversation does not record it, so a retry must run the turn again.
                results.release(key, fingerprint);
            } else {
                results.complete(key, fingerprint, response);
            }
            return response;
        } catch (Throwable e) {
            // Not only RuntimeException: an Error would otherwise leave the claim "running" until it expires, refusing every retry.
            results.release(key, fingerprint);
            throw e;
        }
    }

    /** @return the reply, or a 202 with no body while the turn runs */
    ResponseEntity<ChatResponse> result(String requestId, CallerContext caller) {
        TurnResult result = find(requestId, caller);
        return result.running() ? ResponseEntity.accepted().build() : ResponseEntity.ok(result.response());
    }

    /** @return the reply; or, while the turn runs, a 202 with what it has done so far, and no body when that is nothing */
    ResponseEntity<TurnAnswer> resultWithProgress(String requestId, CallerContext caller) {
        TurnResult result = find(requestId, caller);
        if (!result.running()) {
            return ResponseEntity.ok(result.response());
        }
        TurnProgress.View progress = result.progress().snapshot();
        return progress.isEmpty() ? ResponseEntity.accepted().build() : ResponseEntity.accepted().body(progress);
    }

    private TurnResult find(String requestId, CallerContext caller) {
        return results.find(key(caller, requestId)).orElseThrow(
            () -> new PicsureException(HttpStatus.NOT_FOUND, "turn_not_found", "No reply is stored for this message. Send it again.")
        );
    }
}
