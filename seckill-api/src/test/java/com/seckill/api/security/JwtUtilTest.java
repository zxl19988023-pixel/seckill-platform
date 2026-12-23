package com.seckill.api.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.entity.User;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locks the JWT contract shared with external token issuers such as the k6 load test
 * (HS256 over raw UTF-8 secret bytes, claims iss/sub/username/role/iat/exp).
 */
class JwtUtilTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JwtUtil newJwtUtil(String secret, String issuer) {
        SeckillProperties properties = new SeckillProperties();
        properties.getJwt().setSecret(secret);
        properties.getJwt().setIssuer(issuer);
        properties.getJwt().setExpirationMs(3_600_000L);
        JwtUtil jwtUtil = new JwtUtil(properties);
        jwtUtil.init();
        return jwtUtil;
    }

    private static String b64url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Mirrors loadtest/seckill.js: base64url(header).base64url(payload) + HMAC-SHA256(raw secret). */
    private static String externallySignedToken(String secret, String issuer, long userId, long expSeconds) throws Exception {
        String header = b64url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = b64url(("{\"iss\":\"" + issuer + "\",\"sub\":\"" + userId + "\",\"username\":\"lt" + userId
                + "\",\"role\":\"USER\",\"iat\":" + (expSeconds - 7200) + ",\"exp\":" + expSeconds + "}")
                .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = b64url(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        return signingInput + "." + signature;
    }

    @Test
    void generatesTokenWithExpectedClaimsAndParsesItBack() throws Exception {
        JwtUtil jwtUtil = newJwtUtil(SECRET, "seckill-platform");
        User user = new User();
        user.setId(42L);
        user.setUsername("alice");
        user.setRole("ADMIN");

        String token = jwtUtil.generateToken(user);

        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);
        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertThat(header.get("alg").asText()).isEqualTo("HS256");
        assertThat(payload.get("iss").asText()).isEqualTo("seckill-platform");
        assertThat(payload.get("sub").asText()).isEqualTo("42");
        assertThat(payload.get("username").asText()).isEqualTo("alice");
        assertThat(payload.get("role").asText()).isEqualTo("ADMIN");
        assertThat(payload.get("iat").asLong()).isPositive();
        assertThat(payload.get("exp").asLong()).isGreaterThan(payload.get("iat").asLong());
        assertThat(jwtUtil.getExpirationSeconds()).isEqualTo(3600);

        LoginUser loginUser = jwtUtil.parseToken(token);
        assertThat(loginUser.userId()).isEqualTo(42L);
        assertThat(loginUser.username()).isEqualTo("alice");
        assertThat(loginUser.role()).isEqualTo("ADMIN");
        assertThat(loginUser.isAdmin()).isTrue();
    }

    @Test
    void acceptsExternallySignedTokenWithLoadTestClaimLayout() throws Exception {
        JwtUtil jwtUtil = newJwtUtil(SECRET, "seckill-platform");
        long exp = System.currentTimeMillis() / 1000 + 600;
        String token = externallySignedToken(SECRET, "seckill-platform", 1_000_123L, exp);

        LoginUser loginUser = jwtUtil.parseToken(token);

        assertThat(loginUser.userId()).isEqualTo(1_000_123L);
        assertThat(loginUser.username()).isEqualTo("lt1000123");
        assertThat(loginUser.role()).isEqualTo("USER");
        assertThat(loginUser.isAdmin()).isFalse();
    }

    @Test
    void rejectsWrongIssuerExpiredOrTamperedTokens() throws Exception {
        JwtUtil jwtUtil = newJwtUtil(SECRET, "seckill-platform");
        long future = System.currentTimeMillis() / 1000 + 600;

        String wrongIssuer = externallySignedToken(SECRET, "other-issuer", 7L, future);
        assertThatThrownBy(() -> jwtUtil.parseToken(wrongIssuer)).isInstanceOf(RuntimeException.class);

        String expired = externallySignedToken(SECRET, "seckill-platform", 7L, System.currentTimeMillis() / 1000 - 60);
        assertThatThrownBy(() -> jwtUtil.parseToken(expired)).isInstanceOf(RuntimeException.class);

        String valid = externallySignedToken(SECRET, "seckill-platform", 7L, future);
        String tampered = valid.substring(0, valid.length() - 2) + (valid.endsWith("AA") ? "BB" : "AA");
        assertThatThrownBy(() -> jwtUtil.parseToken(tampered)).isInstanceOf(RuntimeException.class);

        String signedWithOtherSecret = externallySignedToken(SECRET.replace('a', 'b'), "seckill-platform", 7L, future);
        assertThatThrownBy(() -> jwtUtil.parseToken(signedWithOtherSecret)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void refusesToStartWithShortSecret() {
        assertThatThrownBy(() -> newJwtUtil("too-short", "seckill-platform"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void rejectsTokenWithNonNumericSubject() throws Exception {
        JwtUtil jwtUtil = newJwtUtil(SECRET, "seckill-platform");
        String header = b64url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = b64url("{\"iss\":\"seckill-platform\",\"sub\":\"abc\",\"username\":\"u\",\"role\":\"USER\"}"
                .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String token = signingInput + "." + b64url(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));

        assertThatThrownBy(() -> jwtUtil.parseToken(token)).isInstanceOf(SeckillException.class);
    }
}
