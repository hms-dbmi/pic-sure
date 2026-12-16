package edu.harvard.hms.dbmi.avillach.auth.service.impl;

import edu.harvard.hms.dbmi.avillach.auth.entity.ApiKey;
import edu.harvard.hms.dbmi.avillach.auth.enums.LeakedTokenStatus;
import edu.harvard.hms.dbmi.avillach.auth.model.response.ApiKeyCreationResponse;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenOwner;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenResponse;
import edu.harvard.hms.dbmi.avillach.auth.repository.ApiKeyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The API key revoker over the real {@link ApiKeyService}, so keys are minted, hashed, found and revoked the way production does it. Only
 * the repository is replaced, by a map that keeps what the service saves.
 */
class ApiKeyLeakedTokenRevokerTest {

    private final Map<String, ApiKey> keysByHash = new HashMap<>();
    private ApiKeyRepository repository;
    private ApiKeyService apiKeyService;
    private ApiKeyLeakedTokenRevoker revoker;

    @BeforeEach
    void setUp() {
        repository = storingRepository(keysByHash);
        apiKeyService = new ApiKeyService(repository, "test-pepper", "", 90, 365);
        revoker = new ApiKeyLeakedTokenRevoker(apiKeyService);
    }

    @Test
    void anActiveKeyIsFoundThenRevokedThenInactive() {
        ApiKeyCreationResponse key = apiKeyService.generatePlatformKey("Partner", "partner@example.org", null, false);
        LeakedTokenResponse described = new LeakedTokenResponse(
            LeakedTokenStatus.FOUND, key.uuid().toString(), key.displayPrefix(),
            new LeakedTokenOwner("Partner", "partner@example.org", null)
        );

        assertEquals(described, revoker.lookup(key.apiKey()));
        assertTrue(apiKeyService.verifyKey(key.apiKey()).isPresent(), "a lookup must not revoke");

        assertEquals(withStatus(described, LeakedTokenStatus.REVOKED), revoker.revoke(key.apiKey()));
        assertTrue(apiKeyService.verifyKey(key.apiKey()).isEmpty(), "a revoked key must stop working");

        assertEquals(withStatus(described, LeakedTokenStatus.INACTIVE), revoker.revoke(key.apiKey()));
        assertEquals(withStatus(described, LeakedTokenStatus.INACTIVE), revoker.lookup(key.apiKey()));
    }

    @Test
    void anExpiredKeyIsInactiveAndIsLeftAsItIs() {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey("Jane Doe", "jane@example.org");
        ApiKey stored = storedKey(key);
        stored.setExpiresAt(Instant.now().minus(1, ChronoUnit.DAYS));

        assertEquals(LeakedTokenStatus.INACTIVE, revoker.lookup(key.apiKey()).status());
        LeakedTokenResponse revoked = revoker.revoke(key.apiKey());

        assertEquals(LeakedTokenStatus.INACTIVE, revoked.status());
        assertEquals(key.uuid().toString(), revoked.tokenId());
        assertNull(stored.getRevokedAt());
    }

    /**
     * A key with a valid checksum that another deployment minted: well-formed, but not one of ours.
     */
    @Test
    void aWellFormedKeyPsamaNeverMintedIsUnknown() {
        ApiKeyService anotherDeployment = new ApiKeyService(storingRepository(new HashMap<>()), "test-pepper", "", 90, 365);
        String foreignKey = anotherDeployment.generateUserKey(null, null).apiKey();

        assertEquals(LeakedTokenResponse.unknown(), revoker.lookup(foreignKey));
        assertEquals(LeakedTokenResponse.unknown(), revoker.revoke(foreignKey));
        verify(repository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"picsure_u_tooShort", "not-a-key", "picsure_s_an-open-session-token", " "})
    void aTokenThatIsNotAnApiKeyIsUnknownWithoutALookup(String token) {
        assertEquals(LeakedTokenResponse.unknown(), revoker.lookup(token));
        assertEquals(LeakedTokenResponse.unknown(), revoker.revoke(token));
        verify(repository, never()).findByKeyHash(anyString());
    }

    @ParameterizedTest
    @NullAndEmptySource
    void aKeyWithoutAnEmailReturnsTheOwnerEmailAsStored(String storedEmail) {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey("Jane Doe", storedEmail);

        LeakedTokenOwner owner = revoker.revoke(key.apiKey()).owner();

        assertNotNull(owner);
        assertEquals("Jane Doe", owner.name());
        assertEquals(storedEmail, owner.email());
        assertNull(owner.connectionId());
    }

    private ApiKey storedKey(ApiKeyCreationResponse key) {
        return keysByHash.values().stream().filter(stored -> stored.getUuid().equals(key.uuid())).findFirst().orElseThrow();
    }

    private static LeakedTokenResponse withStatus(LeakedTokenResponse response, LeakedTokenStatus status) {
        return new LeakedTokenResponse(status, response.tokenId(), response.displayPrefix(), response.owner());
    }

    /**
     * A repository mock that keeps saved keys in {@code keysByHash}, giving each the identifier the database would.
     */
    private static ApiKeyRepository storingRepository(Map<String, ApiKey> keysByHash) {
        ApiKeyRepository repository = mock(ApiKeyRepository.class);
        when(repository.save(any(ApiKey.class))).thenAnswer(invocation -> {
            ApiKey apiKey = invocation.getArgument(0);
            if (apiKey.getUuid() == null) {
                apiKey.setUuid(UUID.randomUUID());
            }
            keysByHash.put(apiKey.getKeyHash(), apiKey);
            return apiKey;
        });
        when(repository.findByKeyHash(anyString()))
            .thenAnswer(invocation -> Optional.ofNullable(keysByHash.get(invocation.<String>getArgument(0))));
        when(repository.findById(any(UUID.class))).thenAnswer(
            invocation -> keysByHash.values().stream().filter(stored -> stored.getUuid().equals(invocation.getArgument(0))).findFirst()
        );
        return repository;
    }
}
