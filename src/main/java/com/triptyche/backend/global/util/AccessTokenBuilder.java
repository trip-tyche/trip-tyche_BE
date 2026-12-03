package com.triptyche.backend.global.util;

import com.triptyche.backend.global.config.JwtProperties;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import java.util.Date;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AccessTokenBuilder {

    private final JwtSecretKeyManager jwtSecretKeyManager;
    private final JwtProperties jwtProperties;

    public String build(String email, List<String> roles, String provider) {
        return build(email, roles, provider, null);
    }

    public String build(String email, List<String> roles, String provider, String sessionId) {
        Date now = new Date();
        Date validity = new Date(now.getTime() + jwtProperties.accessTokenExpirySeconds() * 1000);

        JwtBuilder builder = Jwts.builder()
                .subject(email)
                .claim("roles", roles)
                .claim("provider", provider);
        if (sessionId != null) {
            builder.claim("sid", sessionId);
        }

        // 알고리즘을 생략하면 키 길이에 따라 HS384/HS512가 골라진다. 기존 토큰과 같게 HS256으로 고정한다.
        return builder
                .issuedAt(now)
                .expiration(validity)
                .signWith(jwtSecretKeyManager.getSecretKey(provider), Jwts.SIG.HS256)
                .compact();
    }
}
