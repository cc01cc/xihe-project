package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Component
public class PluginKvTokenService {
    public static final long TTL_SECONDS = 300;
    public static final String CLAIM_BINDING_ID = "binding_id";
    public static final String CLAIM_PLUGIN_ID = "plugin_id";
    public static final String CLAIM_DIGEST = "digest";
    public static final String CLAIM_SCOPE = "scope";
    private static final String KEY_SUFFIX = "-plugin-kv";
    private final SecretKey key;
    public PluginKvTokenService(
            @Value("${cp.jwt.secret:xihe-cp-jwt-secret-key-change-in-production}") String secret) {
        this.key = Keys.hmacShaKeyFor((secret + KEY_SUFFIX).getBytes(StandardCharsets.UTF_8));
    }
    public String issue(UUID bindingId, String pluginId, String digest, String scope) {
        return issue(bindingId, pluginId, digest, scope, Instant.now());
    }
    String issue(UUID bindingId, String pluginId, String digest, String scope, Instant issuedAt) {
        Instant issued = issuedAt == null ? Instant.now() : issuedAt;
        return Jwts.builder()
                .subject(bindingId.toString())
                .claim(CLAIM_BINDING_ID, bindingId.toString())
                .claim(CLAIM_PLUGIN_ID, pluginId)
                .claim(CLAIM_DIGEST, digest)
                .claim(CLAIM_SCOPE, scope)
                .issuedAt(Date.from(issued))
                .expiration(Date.from(issued.plusSeconds(TTL_SECONDS)))
                .signWith(key)
                .compact();
    }
    PluginKvClaims verify(String token) {
        Claims claims;
        try {
            claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        } catch (JwtException | IllegalArgumentException e) {
            throw unauthenticated("binding token rejected: " + e.getClass().getSimpleName());
        }
        Date expiration = claims.getExpiration();
        if (expiration == null) {
            throw unauthenticated("binding token has no exp claim");
        }
        try {
            return new PluginKvClaims(
                    UUID.fromString(requireString(claims, CLAIM_BINDING_ID)),
                    requireString(claims, CLAIM_PLUGIN_ID),
                    requireString(claims, CLAIM_DIGEST),
                    claims.get(CLAIM_SCOPE, String.class),
                    expiration.toInstant());
        } catch (IllegalArgumentException e) {
            throw unauthenticated("binding token claims invalid: " + e.getMessage());
        }
    }
    private static String requireString(Claims claims, String name) {
        String value = claims.get(name, String.class);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("missing claim " + name);
        }
        return value;
    }
    private static CpApiException unauthenticated(String detail) {
        return new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", detail);
    }
}
