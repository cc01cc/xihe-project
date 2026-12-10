package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2232: the internal hand-off wire must carry the read-only already-targeted bucket.
 *
 * <p>The service-level cases prove the classification; this test pins the projection, because a
 * bucket the service computes but the response forgets would leave the Agent transport back on
 * "not_dispatched" while the platform already delivered the message.</p>
 */
class ChatRunHandoffInternalControllerTest {

    private static final String RUN_ID = UUID.randomUUID().toString();
    private static final String TARGET = UUID.randomUUID().toString();

    @Test
    void alreadyTargetedReachesTheWireUnderItsOwnBucket() {
        AgentHandoffService service = mock(AgentHandoffService.class);
        WakeFanOutService.TargetedWake to = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(), List.of(),
                List.of(new WakeFanOutService.TargetedFailure(TARGET, "already_targeted",
                        "delivery.to")), 1);
        when(service.handoff(anyString(), anyString(), any(List.class), any(List.class),
                any(List.class), any(List.class), anyString()))
                .thenReturn(new AgentHandoffService.HandoffOutcome(RUN_ID,
                        "wake:to:agent:" + RUN_ID, null, to, List.of(), List.of(), List.of()));

        ChatRunHandoffInternalController controller = new ChatRunHandoffInternalController(service);
        ResponseEntity<?> response = controller.handoff(RUN_ID, "key", new ChatRunHandoffInternalController.HandoffRequest(
                "交接", List.of(UUID.fromString(TARGET)), List.of(), List.of(), List.of()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> toBody = (Map<String, Object>) body.get("to");
        assertThat(toBody.get("alreadyTargeted")).isEqualTo(to.alreadyTargeted());
        assertThat(toBody.get("failedTargets")).isEqualTo(List.of());
    }

    @Test
    void anUnknownRunStaysAProblemResponse() {
        AgentHandoffService service = mock(AgentHandoffService.class);
        when(service.handoff(anyString(), anyString(), any(List.class), any(List.class),
                any(List.class), any(List.class), anyString()))
                .thenThrow(new CpApiException(HttpStatus.NOT_FOUND, "HANDOFF_RUN_NOT_FOUND",
                        "Run not found"));
        ChatRunHandoffInternalController controller = new ChatRunHandoffInternalController(service);

        ResponseEntity<?> response = controller.handoff(RUN_ID, "key",
                new ChatRunHandoffInternalController.HandoffRequest("交接",
                        List.of(UUID.fromString(TARGET)), List.of(), List.of(), List.of()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("code")).isEqualTo("HANDOFF_RUN_NOT_FOUND");
    }
}
