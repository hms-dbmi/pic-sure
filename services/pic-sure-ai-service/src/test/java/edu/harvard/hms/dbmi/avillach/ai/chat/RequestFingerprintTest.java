package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class RequestFingerprintTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ChatRequest request(String query) throws Exception {
        return new ChatRequest("hello", "conv-1", "req-1", JSON.readTree(query), null, null);
    }

    @Test
    void theOrderOfAQueryObjectsFieldsDoesNotChangeTheFingerprint() throws Exception {
        assertEquals(
            RequestFingerprint.of(request("{\"select\":[\"a\"],\"phenotypicClause\":{\"x\":1,\"y\":2}}")),
            RequestFingerprint.of(request("{\"phenotypicClause\":{\"y\":2,\"x\":1},\"select\":[\"a\"]}"))
        );
    }

    @Test
    void theOrderOfAListStillChangesTheFingerprint() throws Exception {
        assertNotEquals(
            RequestFingerprint.of(request("{\"select\":[\"a\",\"b\"]}")), RequestFingerprint.of(request("{\"select\":[\"b\",\"a\"]}"))
        );
    }

    @Test
    void anOpenAccessRequestIsNotTheSameRequestAsTheSameMessageWithoutIt() {
        assertNotEquals(
            RequestFingerprint.of(new ChatRequest("hello", "c", "r", null, null, null, true)),
            RequestFingerprint.of(new ChatRequest("hello", "c", "r", null, null, null, null))
        );
        assertEquals(
            RequestFingerprint.of(new ChatRequest("hello", "c", "r", null, null, null, false)),
            RequestFingerprint.of(new ChatRequest("hello", "c", "r", null, null, null, null))
        );
    }

    @Test
    void theSameMessageWithAPaperIsADifferentTurn() {
        ChatRequest without = new ChatRequest("hello", "c", "r", null, null, null, null, null);
        ChatRequest with = new ChatRequest("hello", "c", "r", null, null, null, null, "paper-1");
        ChatRequest other = new ChatRequest("hello", "c", "r", null, null, null, null, "paper-2");

        assertNotEquals(RequestFingerprint.of(without), RequestFingerprint.of(with));
        assertNotEquals(RequestFingerprint.of(with), RequestFingerprint.of(other));
        assertEquals(RequestFingerprint.of(without), RequestFingerprint.of(new ChatRequest("hello", "c", "r", null, null, null)));
    }
}
