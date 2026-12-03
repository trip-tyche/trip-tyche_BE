package com.triptyche.backend.global.util;

import com.triptyche.backend.domain.user.model.UserRole;
import com.triptyche.backend.global.config.JwtProperties;
import io.jsonwebtoken.Jwts;
import java.util.Date;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class GuestTokenBuilder {

    private final JwtSecretKeyManager jwtSecretKeyManager;
    private final JwtProperties jwtProperties;

    public String build(String email, String provider) {
        Date now = new Date();
        Date validity = new Date(now.getTime() + jwtProperties.guestTokenExpirySeconds() * 1000);

        return Jwts.builder()
                .subject(email)
                .claim("roles", List.of(UserRole.GUEST.authority()))
                .claim("provider", provider)
                .issuedAt(now)
                .expiration(validity)
                .signWith(jwtSecretKeyManager.getSecretKey(provider), Jwts.SIG.HS256)
                .compact();
    }
}
