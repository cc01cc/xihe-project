package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1413 (split out of 1398 defect C): the user-facing email is optional.
 *
 * <p>The regression surface is the CP registration path: a null or blank email must persist as
 * NULL (never ""), derive a username and name, skip the email-uniqueness probe, and still issue a
 * usable access token. The token assertions use a real {@link JwtTokenProvider} so a null email
 * claim is exercised against JJWT rather than mocked away.
 */
class AuthServiceEmailNullableTest {

    private static final String SECRET = "task-1413-test-secret-at-least-32-bytes-long!!";

    @Test
    void nullEmail_registersWithNullEmail_derivingUsernameAndName() {
        AuthService service = service(repository());

        User user = service.registerUser(new RegisterRequest(null, "pw-12345678", null, null));

        assertNull(user.getEmail());
        assertEquals("user", user.getUsername());
        assertEquals("user", user.getName());
    }

    @Test
    void blankEmail_isNormalizedToNull() {
        for (String blank : new String[] {"", "   ", "\t"}) {
            AuthService service = service(repository());

            User user = service.registerUser(new RegisterRequest(blank, "pw-12345678", null, null));

            assertNull(user.getEmail(), "[" + blank + "] must normalize to null");
        }
    }

    @Test
    void nullEmail_skipsTheEmailUniquenessProbe() {
        UserRepository repository = repository();
        clearInvocations(repository);

        service(repository).registerUser(new RegisterRequest(null, "pw-12345678", null, null));

        verify(repository, never()).existsByEmail(any());
    }

    @Test
    void nullEmail_registrationIssuesUsableTokens() {
        AuthService service = service(repository());
        JwtTokenProvider jwt = jwt();

        User user = service.registerUser(new RegisterRequest(null, "pw-12345678", null, null));
        AuthResponse response = service.issueTokens(user, null);

        assertNotNull(response.getAccessToken());
        assertTrue(jwt.validateToken(response.getAccessToken()));
        assertNull(response.getUser().getEmail());
    }

    @Test
    void presentEmail_isPreserved_andNameDefaultsToLocalPart() {
        AuthService service = service(repository());

        User user = service.registerUser(
                new RegisterRequest("zhang@example.com", "pw-12345678", null, null));

        assertEquals("zhang@example.com", user.getEmail());
        assertEquals("zhang", user.getName());
        assertEquals("zhang", user.getUsername());
    }

    private static JwtTokenProvider jwt() {
        return new JwtTokenProvider(SECRET, 900, 604800);
    }

    private static UserRepository repository() {
        UserRepository repository = mock(UserRepository.class);
        when(repository.existsByEmail(anyString())).thenReturn(false);
        when(repository.existsByUsername(anyString())).thenReturn(false);
        when(repository.save(any())).thenAnswer(inv -> {
            User user = inv.getArgument(0);
            user.setId(UUID.randomUUID());
            return user;
        });
        return repository;
    }

    private static AuthService service(UserRepository repository) {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("$2a$10$encoded-hash");
        return new AuthService(repository, encoder, jwt(),
                mock(GrantDefaultService.class),
                mock(InstanceOwnershipService.class),
                mock(CapabilityProjectionService.class),
                mock(com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService.class),
                mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
    }
}
