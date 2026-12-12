package com.cc01cc.p.xihe.cp.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.cc01cc.p.xihe.cp.config.AccessTokenAuthenticator;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AccessTokenAuthenticatorTest {
    private static final String TOKEN = "token";
    private static final UUID USER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private JwtTokenProvider jwtTokenProvider;
    private UserRepository userRepository;
    private AccessTokenAuthenticator authenticator;
    @BeforeEach
    void setUp() {
        jwtTokenProvider = mock(JwtTokenProvider.class);
        userRepository = mock(UserRepository.class);
        authenticator = new AccessTokenAuthenticator(jwtTokenProvider, userRepository);
        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
    }
    private static User persistedUser(int tokenVersion) {
        User user = new User("owner@test.com", "hash", "Owner", "owner");
        user.setId(USER_ID);
        user.setTokenVersion(tokenVersion);
        return user;
    }
    @Test
    void matchingEpochAuthenticates() {
        when(jwtTokenProvider.getUserIdFromToken(TOKEN)).thenReturn(USER_ID.toString());
        when(jwtTokenProvider.getTokenVersionFromToken(TOKEN)).thenReturn(2);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(persistedUser(2)));
        Optional<AccessTokenAuthenticator.AuthenticatedUser> result = authenticator.authenticate(TOKEN);
        assertTrue(result.isPresent());
        assertEquals(USER_ID.toString(), result.get().userId());
        assertEquals(2, result.get().tokenVersion());
    }
    @Test
    void invalidSignatureIsRejected() {
        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(false);
        assertTrue(authenticator.authenticate(TOKEN).isEmpty());
    }
    @Test
    void nonUuidSubjectIsRejectedWithoutThrowing() {
        when(jwtTokenProvider.getUserIdFromToken(TOKEN)).thenReturn("internal-service");
        assertFalse(authenticator.authenticate(TOKEN).isPresent());
    }
    @Test
    void unknownUserRowIsRejected() {
        when(jwtTokenProvider.getUserIdFromToken(TOKEN)).thenReturn(USER_ID.toString());
        when(userRepository.findById(USER_ID)).thenReturn(Optional.empty());
        assertFalse(authenticator.authenticate(TOKEN).isPresent());
    }
    @Test
    void missingTokenVersionClaimIsRejected() {
        when(jwtTokenProvider.getUserIdFromToken(TOKEN)).thenReturn(USER_ID.toString());
        when(jwtTokenProvider.getTokenVersionFromToken(TOKEN)).thenReturn(null);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(persistedUser(0)));
        assertFalse(authenticator.authenticate(TOKEN).isPresent());
    }
    @Test
    void staleTokenVersionIsRejected() {
        when(jwtTokenProvider.getUserIdFromToken(TOKEN)).thenReturn(USER_ID.toString());
        when(jwtTokenProvider.getTokenVersionFromToken(TOKEN)).thenReturn(0);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(persistedUser(1)));
        assertFalse(authenticator.authenticate(TOKEN).isPresent());
    }
    @Test
    void missingTokenIsRejected() {
        assertTrue(authenticator.authenticate(null).isEmpty());
        assertTrue(authenticator.authenticate("  ").isEmpty());
        org.mockito.Mockito.verify(userRepository, org.mockito.Mockito.never()).findById(any(UUID.class));
        org.mockito.Mockito.verify(jwtTokenProvider, org.mockito.Mockito.never()).getUserIdFromToken(anyString());
    }
}
