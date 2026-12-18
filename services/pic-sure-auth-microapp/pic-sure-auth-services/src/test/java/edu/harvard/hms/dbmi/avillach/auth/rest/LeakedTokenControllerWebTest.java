package edu.harvard.hms.dbmi.avillach.auth.rest;

import edu.harvard.hms.dbmi.avillach.auth.enums.LeakedTokenStatus;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenOwner;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenResponse;
import edu.harvard.hms.dbmi.avillach.auth.service.LeakedTokenRevoker;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The leaked-token endpoints on the wire, through real JSON binding and this service's own {@code ObjectMapper}. The secret scanning
 * service's client is written against these exact bodies, so they are compared character for character.
 */
class LeakedTokenControllerWebTest {

    private static final String TOKEN = "picsure_u_00000000000000000000000000000000000000000003tr27S";
    private static final String BODY = "{\"token\":\"" + TOKEN + "\"}";
    private static final String TOKEN_ID = "8694e3d4-5cb4-410f-8431-993445e6d3f6";

    private LeakedTokenRevoker revoker;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        revoker = mock(LeakedTokenRevoker.class);
        when(revoker.type()).thenReturn("api-key");
        mockMvc = FrozenWire.mockMvc(new LeakedTokenController(List.of(revoker)));
    }

    @Test
    void aFoundTokenIsItsStatusIdentityAndOwner() throws Exception {
        when(revoker.lookup(TOKEN)).thenReturn(described(LeakedTokenStatus.FOUND, new LeakedTokenOwner("Jane Doe", "jane@example.org", null)));

        mockMvc.perform(post("/leaked-tokens/api-key/lookup").contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andExpect(
                content().string(
                    "{\"status\":\"found\",\"tokenId\":\"" + TOKEN_ID + "\",\"displayPrefix\":\"00000000\","
                        + "\"owner\":{\"name\":\"Jane Doe\",\"email\":\"jane@example.org\",\"connectionId\":null}}"
                )
            );
    }

    @Test
    void aRevokedTokenWithNoOwnerDetailsKeepsEveryOwnerMember() throws Exception {
        when(revoker.revoke(TOKEN)).thenReturn(described(LeakedTokenStatus.REVOKED, new LeakedTokenOwner(null, "", null)));

        mockMvc.perform(post("/leaked-tokens/api-key/revoke").contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andExpect(
                content().string(
                    "{\"status\":\"revoked\",\"tokenId\":\"" + TOKEN_ID + "\",\"displayPrefix\":\"00000000\","
                        + "\"owner\":{\"name\":null,\"email\":\"\",\"connectionId\":null}}"
                )
            );
    }

    @Test
    void anInactiveTokenIsWrittenInLowerCase() throws Exception {
        when(revoker.revoke(TOKEN)).thenReturn(described(LeakedTokenStatus.INACTIVE, new LeakedTokenOwner("Jane Doe", null, null)));

        mockMvc.perform(post("/leaked-tokens/api-key/revoke").contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andExpect(
                content().string(
                    "{\"status\":\"inactive\",\"tokenId\":\"" + TOKEN_ID + "\",\"displayPrefix\":\"00000000\","
                        + "\"owner\":{\"name\":\"Jane Doe\",\"email\":null,\"connectionId\":null}}"
                )
            );
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void anUnknownTokenIsTheStatusAlone(String action) throws Exception {
        when(revoker.lookup(TOKEN)).thenReturn(LeakedTokenResponse.unknown());
        when(revoker.revoke(TOKEN)).thenReturn(LeakedTokenResponse.unknown());

        mockMvc.perform(post("/leaked-tokens/api-key/" + action).contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andExpect(content().string("{\"status\":\"unknown\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void anUnregisteredTypeIs404AndReachesNoRevoker(String action) throws Exception {
        mockMvc.perform(post("/leaked-tokens/long-term-token/" + action).contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isNotFound()).andExpect(content().string("{\"message\":\"Unknown token type.\",\"content\":null}"));

        verify(revoker).type();
        verifyNoMoreInteractions(revoker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"token\":null}", "{\"token\":\"\"}", "{\"token\":\"  \"}"})
    void aMissingOrBlankTokenIs400AndReachesNoRevoker(String body) throws Exception {
        mockMvc.perform(post("/leaked-tokens/api-key/revoke").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isBadRequest()).andExpect(content().string("{\"message\":\"A token is required.\",\"content\":null}"));

        verify(revoker).type();
        verifyNoMoreInteractions(revoker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{ this is not json"})
    void aMissingOrUnreadableBodyIs400AndReachesNoRevoker(String body) throws Exception {
        mockMvc.perform(post("/leaked-tokens/api-key/revoke").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isBadRequest());

        verify(revoker).type();
        verifyNoMoreInteractions(revoker);
    }

    @Test
    void theAuditMetadataNamesTheTypeResultAndTokenIdAndNothingElse() throws Exception {
        when(revoker.revoke(TOKEN)).thenReturn(described(LeakedTokenStatus.REVOKED, new LeakedTokenOwner("Jane Doe", "jane@example.org", null)));

        MvcResult result = mockMvc.perform(post("/leaked-tokens/api-key/revoke").contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andReturn();

        assertEquals(
            Map.of("leaked_token_type", "api-key", "leaked_token_result", "revoked", "leaked_token_id", TOKEN_ID),
            AuditAttributes.getMetadata(result.getRequest())
        );
    }

    @Test
    void anUnknownTokenRecordsNoTokenId() throws Exception {
        when(revoker.lookup(TOKEN)).thenReturn(LeakedTokenResponse.unknown());

        MvcResult result = mockMvc.perform(post("/leaked-tokens/api-key/lookup").contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isOk()).andReturn();

        assertEquals(
            Map.of("leaked_token_type", "api-key", "leaked_token_result", "unknown"), AuditAttributes.getMetadata(result.getRequest())
        );
    }

    private static LeakedTokenResponse described(LeakedTokenStatus status, LeakedTokenOwner owner) {
        return new LeakedTokenResponse(status, TOKEN_ID, "00000000", owner);
    }
}
