package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class AccessTokenAuthenticator {
    private static final Logger logger = LoggerFactory.getLogger(AccessTokenAuthenticator.class);
    public record AuthenticatedUser(String userId, int tokenVersion) {}
    private final JwtTokenProvider jwtTokenProvider;
    private final UserRepository userRepository;
    public AccessTokenAuthenticator(JwtTokenProvider jwtTokenProvider, UserRepository userRepository) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.userRepository = userRepository;
    }
    public Optional<AuthenticatedUser> authenticate(String token) {
        if (token == null || token.isBlank() || !jwtTokenProvider.validateToken(token)) {
            return Optional.empty();
        }
        String subject;
        try {
            subject = jwtTokenProvider.getUserIdFromToken(token);
        } catch (RuntimeException e) {
            logger.debug("[AUTH] access token payload unreadable: {}", e.getMessage());
            return Optional.empty();
        }
        UUID userId;
        try {
            userId = UUID.fromString(subject);
        } catch (IllegalArgumentException | NullPointerException e) {
            logger.debug("[AUTH] access token rejected reason=non_uuid_subject");
            return Optional.empty();
        }
        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            logger.debug("[AUTH] access token rejected reason=unknown_subject userId={}", userId);
            return Optional.empty();
        }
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
            logger.debug("[AUTH] access token rejected reason=token_version_mismatch userId={}"
                    + " claim={} current={}", userId, claimVersion, user.getTokenVersion());
            return Optional.empty();
        }
        return Optional.of(new AuthenticatedUser(userId.toString(), claimVersion));
    }
}
