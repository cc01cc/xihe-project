package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The single access-token decision point.
 *
 * <p>A request is authenticated only when <b>all</b> of the following hold, and
 * every failure mode is a plain "no authentication" — never an exception, so the
 * security chain answers 401 {@code AUTHORIZATION_REQUIRED} instead of a 500:
 *
 * <table>
 *   <caption>fail-closed states (spec/security/authentication.md)</caption>
 *   <tr><th>state</th><th>condition</th></tr>
 *   <tr><td>subject</td><td>{@code sub} is not a UUID ({@code UUID.fromString} would throw)</td></tr>
 *   <tr><td>user</td><td>{@code sub} is a UUID but no such user row exists</td></tr>
 *   <tr><td>epoch</td><td>{@code tv} is missing, or {@code tv != users.token_version}</td></tr>
 * </table>
 *
 * <p>Both {@link JwtAuthenticationFilter} (Authentication) and
 * {@link TenantContextInterceptor} (tenant context) call this one method, so the
 * two layers cannot drift. There is no cache: the row is read by primary key per
 * request.
 */
@Component
public class AccessTokenAuthenticator {

    private static final Logger logger = LoggerFactory.getLogger(AccessTokenAuthenticator.class);

    /**
     * Resolved caller facts: the access token carries no role claim, so no role is reported here —
     * capabilities are resolved from role bindings by {@code AuthzContext}. The epoch still comes
     * from the user row.
     */
    public record AuthenticatedUser(String userId, int tokenVersion) {}

    private final JwtTokenProvider jwtTokenProvider;
    private final UserRepository userRepository;

    public AccessTokenAuthenticator(JwtTokenProvider jwtTokenProvider, UserRepository userRepository) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.userRepository = userRepository;
    }

    /** Empty means "do not authenticate this request": any fail-closed state or invalid signature. */
    public Optional<AuthenticatedUser> authenticate(String token) {
        if (token == null || token.isBlank() || !jwtTokenProvider.validateToken(token)) {
            return Optional.empty();
        }
        String subject;
        try {
            subject = jwtTokenProvider.getUserIdFromToken(token);
        } catch (RuntimeException e) {
            // A signed token whose payload cannot be read is not a 500: it is a
            // failed authentication, exactly like an invalid signature.
            logger.debug("[AUTH] access token payload unreadable: {}", e.getMessage());
            return Optional.empty();
        }
        UUID userId;
        try {
            userId = UUID.fromString(subject);
        } catch (IllegalArgumentException | NullPointerException e) {
            // A non-UUID subject (test tokens minted with opaque subjects) must not
            // bubble up as a 500 — the filter has no try/catch of its own.
            logger.debug("[AUTH] access token rejected reason=non_uuid_subject");
            return Optional.empty();
        }

        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            // The subject names no user row: deleted, never persisted, or forged.
            logger.debug("[AUTH] access token rejected reason=unknown_subject userId={}", userId);
            return Optional.empty();
        }
        // A disabled or soft-deleted account never authenticates again, even with a
        // not-yet-expired token and a matching epoch: a disabled account must not be
        // revivable by simply not bumping the epoch. The lifecycle write bumps
        // token_version in the same transaction, so this branch only covers the window
        // where a token was issued before the bump — it must still be refused rather
        // than trusted. Same fail-closed shape as the states above: no authentication,
        // never an exception (the filter has no try/catch).
        if (!user.isUsable()) {
            logger.debug("[AUTH] access token rejected reason=account_not_active userId={}"
                    + " status={} deleted={}", userId, user.getStatus(), user.getDeletedAt() != null);
            return Optional.empty();
        }

        Integer claimVersion;
        try {
            claimVersion = jwtTokenProvider.getTokenVersionFromToken(token);
        } catch (RuntimeException e) {
            logger.debug("[AUTH] access token epoch unreadable: {}", e.getMessage());
            return Optional.empty();
        }
        if (claimVersion == null || claimVersion != user.getTokenVersion()) {
            // Pre-epoch token (no `tv`) or a token issued before the last bump.
            logger.debug("[AUTH] access token rejected reason=token_version_mismatch userId={}"
                    + " claim={} current={}", userId, claimVersion, user.getTokenVersion());
            return Optional.empty();
        }

        return Optional.of(new AuthenticatedUser(userId.toString(), claimVersion));
    }
}
