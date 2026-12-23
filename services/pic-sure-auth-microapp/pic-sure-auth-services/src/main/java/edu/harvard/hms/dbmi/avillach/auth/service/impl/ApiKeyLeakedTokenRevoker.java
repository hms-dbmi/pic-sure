package edu.harvard.hms.dbmi.avillach.auth.service.impl;

import edu.harvard.hms.dbmi.avillach.auth.entity.ApiKey;
import edu.harvard.hms.dbmi.avillach.auth.enums.LeakedTokenStatus;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenOwner;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenResponse;
import edu.harvard.hms.dbmi.avillach.auth.service.LeakedTokenRevoker;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * The leaked-token revoker for open-access API keys, user and platform alike. An API key has no user behind it, so its owner is the name
 * and email stored on the key, passed on as stored, and it has no connection.
 */
@Component
public class ApiKeyLeakedTokenRevoker implements LeakedTokenRevoker {

    public static final String TYPE = "api-key";

    private final ApiKeyService apiKeyService;

    @Autowired
    public ApiKeyLeakedTokenRevoker(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public LeakedTokenResponse lookup(String token) {
        return apiKeyService.findByPlaintext(token)
            .map(apiKey -> describe(apiKey, apiKeyService.isActive(apiKey) ? LeakedTokenStatus.FOUND : LeakedTokenStatus.INACTIVE))
            .orElseGet(LeakedTokenResponse::unknown);
    }

    @Override
    public LeakedTokenResponse revoke(String token) {
        Optional<ApiKey> found = apiKeyService.findByPlaintext(token);
        if (found.isEmpty()) {
            return LeakedTokenResponse.unknown();
        }
        ApiKey apiKey = found.get();
        if (!apiKeyService.isActive(apiKey)) {
            return describe(apiKey, LeakedTokenStatus.INACTIVE);
        }
        apiKeyService.revokeKey(apiKey.getUuid());
        return describe(apiKey, LeakedTokenStatus.REVOKED);
    }

    private static LeakedTokenResponse describe(ApiKey apiKey, LeakedTokenStatus status) {
        return new LeakedTokenResponse(
            status, apiKey.getUuid().toString(), apiKey.getDisplayPrefix(), new LeakedTokenOwner(apiKey.getName(), apiKey.getEmail(), null)
        );
    }
}
