package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.summary.SummaryProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-2093: both Run-scoped compaction entries carry the frozen summary config. */
class ContextServiceRunConfigTest extends AbstractH2Test {

    private static final String TEST_WS = "aaaaaaa3-0000-0000-0000-000000000000";
    private static final String TEST_USER = "aaaaaaa4-0000-0000-0000-000000000000";

    @Autowired
    private ContextService contextService;

    @MockitoBean
    private SummaryProvider summaryProvider;

    @BeforeEach
    void setUpSummary() {
        reset(summaryProvider);
        when(summaryProvider.summarize(any())).thenReturn(new SummaryProvider.SummaryResult(
                "[Goal] frozen config", "rule", "", 1L, "estimated", null, null));
    }

    @Test
    void compactForwardsFrozenRunSummaryConfig() {
        String sessionId = seedConversation();
        SummaryProvider.RunSummaryConfig config = frozenConfig();

        contextService.compact(sessionId, TEST_WS, TEST_USER, null, "auto", null, null, config);

        ArgumentCaptor<SummaryProvider.SummaryRequest> captor =
                ArgumentCaptor.forClass(SummaryProvider.SummaryRequest.class);
        verify(summaryProvider).summarize(captor.capture());
        assertThat(captor.getValue().runConfig()).isEqualTo(config);
    }

    @Test
    void compactForOverflowForwardsFrozenRunSummaryConfig() {
        String sessionId = seedConversation();
        SummaryProvider.RunSummaryConfig config = frozenConfig();

        contextService.compactForOverflow(sessionId, TEST_WS, TEST_USER, null, config);

        ArgumentCaptor<SummaryProvider.SummaryRequest> captor =
                ArgumentCaptor.forClass(SummaryProvider.SummaryRequest.class);
        verify(summaryProvider).summarize(captor.capture());
        assertThat(captor.getValue().runConfig()).isEqualTo(config);
    }

    private String seedConversation() {
        String sessionId = UUID.randomUUID().toString();
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
                "workspace_id", TEST_WS,
                "user_id", TEST_USER,
                "epoch_id", "e1",
                "baseline_hash", "h1",
                "system_messages", List.of("sys")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "frozen config probe")));
        return sessionId;
    }

    private SummaryProvider.RunSummaryConfig frozenConfig() {
        return new SummaryProvider.RunSummaryConfig(
                "frozen-provider", "frozen-model",
                "44444444-4444-4444-4444-444444444444", 7L,
                Map.of("values", Map.of("model-config", Map.of(
                                "defaults", "{\"summaryProvider\":\"rule\"}")),
                        "digest", "sha256:frozen",
                        "boundsRevision", "bounds-7"));
    }
}
