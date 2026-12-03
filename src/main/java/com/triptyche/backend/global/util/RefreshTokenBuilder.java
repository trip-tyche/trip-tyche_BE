package com.triptyche.backend.global.util;

import com.triptyche.backend.global.config.JwtProperties;
import io.jsonwebtoken.Jwts;
import java.util.Date;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RefreshTokenBuilder {

    private final JwtSecretKeyManager jwtSecretKeyManager;
    private final JwtProperties jwtProperties;

    public String build(String email, String provider, String sessionId) {
        Date now = new Date();
        Date validity = new Date(now.getTime() + jwtProperties.refreshTokenExpirySeconds() * 1000);

        return Jwts.builder()
                .subject(email)
                .claim("provider", provider)
                .id(sessionId)
                .issuedAt(now)
                .expiration(validity)
                .signWith(jwtSecretKeyManager.getSecretKey(provider), Jwts.SIG.HS256)
                .compact();
    }
}
