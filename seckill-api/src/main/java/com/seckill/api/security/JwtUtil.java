package com.seckill.api.security;

import com.seckill.common.api.ErrorCode;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.entity.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * HS256 JWT helper. The secret is validated at startup and must be at least 32 bytes.
 */
@Component
public class JwtUtil {

    private final SeckillProperties properties;
    private SecretKey key;

    public JwtUtil(SeckillProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    void init() {
        String secret = properties.getJwt().getSecret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "JWT_SECRET must be set to a random value of at least 32 bytes (e.g. `openssl rand -base64 48`)");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    public String generateToken(User user) {
        Date now = new Date();
        Date expiration = new Date(now.getTime() + properties.getJwt().getExpirationMs());
        return Jwts.builder()
                .issuer(properties.getJwt().getIssuer())
                .subject(String.valueOf(user.getId()))
                .claim("username", user.getUsername())
                .claim("role", user.getRole())
                .issuedAt(now)
                .expiration(expiration)
                // Pin HS256 regardless of secret length so the token contract is deterministic
                // (and matches external token issuers such as the k6 load test).
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    public long getExpirationSeconds() {
        return properties.getJwt().getExpirationMs() / 1000;
    }

    /**
     * Parses and validates a token.
     *
     * @throws JwtException if the token is malformed, expired, has a wrong issuer or signature
     */
    public LoginUser parseToken(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .requireIssuer(properties.getJwt().getIssuer())
                .build()
                .parseSignedClaims(token)
                .getPayload();
        long userId;
        try {
            userId = Long.parseLong(claims.getSubject());
        } catch (NumberFormatException e) {
            throw new SeckillException(ErrorCode.TOKEN_INVALID);
        }
        String username = claims.get("username", String.class);
        String role = claims.get("role", String.class);
        if (username == null || role == null) {
            throw new SeckillException(ErrorCode.TOKEN_INVALID);
        }
        return new LoginUser(userId, username, role);
    }
}
