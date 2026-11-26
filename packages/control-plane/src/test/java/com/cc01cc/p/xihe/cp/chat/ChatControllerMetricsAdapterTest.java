package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics;
import com.cc01cc.p.xihe.cp.status.BuildVersion;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-1150: the CP-side adapter, not the metric, is where a wrong tag hides.
 *
 * <p>{@link ChatController} sees CP's own vocabulary — the durable run status ({@code succeeded},
 * {@code partial}, {@code ambiguous}, {@code failed}) and the stable error codes from
 * {@code DEV-004 §6.3}. The card fixes the metric's tag set to {@code succeeded|failed|rejected},
 * so the mapping between the two has to be an assertion: silently passing {@code partial} through
 * would create a fourth series nobody planned, and mapping {@code ambiguous} to {@code succeeded}
 * would inflate the success count.
 */
class ChatControllerMetricsAdapterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ChatController controller = new ChatController(
            new com.fasterxml.jackson.databind.ObjectMapper(),
            org.mockito.Mockito.mock(SseEmitterManager.class),
            org.mockito.Mockito.mock(ApprovalService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.context.service.ContextService.class),
            org.mockito.Mockito.mock(ChatSubmissionService.class),
            org.mockito.Mockito.mock(FollowUpQueueService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.service.SessionService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.service.AgentPrincipalService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.service.SessionParticipantService.class),
            org.mockito.Mockito.mock(WakeFanOutService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.service.ParticipantCapabilityService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.files.ChatAttachmentService.class),
            org.mockito.Mockito.mock(ChatActiveRunRegistry.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.status.HealthMonitor.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.status.RequestQueue.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.config.EmbeddingProfileService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.provider.ApiRequestValidator.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.config.ConfigService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy.class),
            org.mockito.Mockito.mock(ChatRunCancellationService.class),
            org.mockito.Mockito.mock(ChatRunTerminalService.class),
            org.mockito.Mockito.mock(ChatRunReadService.class),
            org.mockito.Mockito.mock(ChatRunTransportService.class),
            org.mockito.Mockito.mock(SessionMonitorService.class),
            org.mockito.Mockito.mock(ChatRunLifecycleService.class),
            org.mockito.Mockito.mock(MessageReadService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.context.service.ContextSourceRefreshService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.usage.UsageCostMapper.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.service.ContextTemplateSourceService.class),
            org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class),
            new com.cc01cc.p.xihe.cp.policy.ResourceGovernor(),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.context.service.MentionPathResolver.class),
            org.mockito.Mockito.mock(ContextFingerprintRecorder.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.chat.UserQuestionService.class),
            org.mockito.Mockito.mock(com.cc01cc.p.xihe.cp.event.UserChannelPort.class),
            org.mockito.Mockito.mock(ProviderRequestFingerprintRecorder.class),
            org.mockito.Mockito.mock(ChatRunDispatchQueueService.class));

    @Test
    void durableStatusMapsOntoTheTwoAllowedOutcomeTags() {
        assertEquals(CpBusinessMetrics.OUTCOME_SUCCEEDED, ChatController.metricOutcome("succeeded"));
        // Anything that is not a clean success is a failure: partial answers and ambiguous terminations
        // must not inflate the success count (the card's tag set has no third run outcome).
        assertEquals(CpBusinessMetrics.OUTCOME_FAILED, ChatController.metricOutcome("partial"));
        assertEquals(CpBusinessMetrics.OUTCOME_FAILED, ChatController.metricOutcome("ambiguous"));
        assertEquals(CpBusinessMetrics.OUTCOME_FAILED, ChatController.metricOutcome("failed"));
        assertEquals(CpBusinessMetrics.OUTCOME_FAILED, ChatController.metricOutcome(null));
    }

    @Test
    void rejectedRunsNeverEnterTheDurationHistogram() {
        // The public injection constructor: this test only cares about the adapter, and the build
        // commit tag is whatever the classpath stamp says (asserted elsewhere).
        controller.setBusinessMetrics(new CpBusinessMetrics(
                registry, new MockEnvironment(), new BuildVersion()));
        controller.countRunStarted("run-1");
        controller.countRunRejected("run-1", "CHAT_IN_PROGRESS");

        Counter rejected = registry.get(CpBusinessMetrics.RUNS)
                .tag("outcome", CpBusinessMetrics.OUTCOME_REJECTED).counter();
        assertEquals(1.0, rejected.count());
        assertNull(registry.find(CpBusinessMetrics.RUNS).tag("outcome", "failed").counter(),
                "a refusal must not be re-labelled as a failed run");
        assertEquals(0L, registry.get(CpBusinessMetrics.RUN_DURATION).timer().count(),
                "the run never executed, so it has no duration");
    }
}
