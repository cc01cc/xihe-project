package com.cc01cc.p.xihe.cp.event;

import com.cc01cc.p.xihe.cp.config.AccessTokenAuthenticator;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1661: the user-events route is a user-level pipe. Authentication is Bearer-only, the tenant
 * principal and the token subject must agree, and the explicit subscriber-limit refusal must survive
 * the controller boundary instead of becoming a generic failure.
 */
class UserChannelControllerTest {

    private static final String USER_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final String USER_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

    private UserChannelSseManager channel;
    private AccessTokenAuthenticator tokens;
    private UserChannelController controller;

    @BeforeEach
    void setUp() {
        channel = mock(UserChannelSseManager.class);
        tokens = mock(AccessTokenAuthenticator.class);
        controller = new UserChannelController(channel, tokens);
        TenantContext.setUserId(USER_A);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void rejectsMissingOrMismatchedBearerWithoutOpeningAStream() {
        when(tokens.authenticate("missing")).thenReturn(Optional.empty());
        ResponseEntity<?> missing = controller.subscribe("Bearer missing");
        assertEquals(HttpStatus.FORBIDDEN, missing.getStatusCode());
        assertEquals("FORBIDDEN", ((Map<?, ?>) missing.getBody()).get("code"));

        when(tokens.authenticate("other"))
                .thenReturn(Optional.of(new AccessTokenAuthenticator.AuthenticatedUser(USER_B, 0)));
        ResponseEntity<?> mismatch = controller.subscribe("Bearer other");
        assertEquals(HttpStatus.FORBIDDEN, mismatch.getStatusCode(),
                "the token subject must match the request's tenant principal");
        assertEquals("FORBIDDEN", ((Map<?, ?>) mismatch.getBody()).get("code"));

        verify(channel, never()).register(USER_A, 0);
        verify(channel, never()).register(USER_B, 0);
    }

    @Test
    void opensTheUserLevelStreamForTheMatchingBearerWithoutWorkspaceContext() {
        SseEmitter emitter = new SseEmitter(0L);
        when(tokens.authenticate("good"))
                .thenReturn(Optional.of(new AccessTokenAuthenticator.AuthenticatedUser(USER_A, 3)));
        when(channel.register(USER_A, 3)).thenReturn(emitter);

        ResponseEntity<?> response = controller.subscribe("Bearer good");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertInstanceOf(SseEmitter.class, response.getBody());
        verify(channel).register(USER_A, 3);
    }

    @Test
    void preservesTheExplicitSubscriberLimitProblem() {
        when(tokens.authenticate("good"))
                .thenReturn(Optional.of(new AccessTokenAuthenticator.AuthenticatedUser(USER_A, 0)));
        when(channel.register(USER_A, 0)).thenThrow(new CpApiException(
                HttpStatus.TOO_MANY_REQUESTS, "USER_CHANNEL_FULL", "too many tabs"));

        ResponseEntity<?> response = controller.subscribe("Bearer good");

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertEquals("USER_CHANNEL_FULL", ((Map<?, ?>) response.getBody()).get("code"));
    }
}
