package edu.harvard.hms.dbmi.avillach.auth.service.impl;

import java.util.Date;

import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenIdentityResponse;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import org.springframework.stereotype.Service;

@Service
public class TokenIdentityService {
    private final JWTUtil jwtUtil;

    public TokenIdentityService(JWTUtil jwtUtil) {
        this.jwtUtil = jwtUtil;
    }

    public TokenIdentityResponse verify(String token) {
        return jwtUtil.parseTokenAllowingExpiration(token).map(claims -> {
            Date expiration = claims.getExpiration();
            return new TokenIdentityResponse(
                true, expiration != null && expiration.getTime() <= System.currentTimeMillis(), claims.getSubject()
            );
        }).orElseGet(TokenIdentityResponse::rejected);
    }
}
