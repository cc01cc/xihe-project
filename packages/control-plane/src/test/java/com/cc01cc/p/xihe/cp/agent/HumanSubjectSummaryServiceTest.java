package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.PrincipalSessionReadService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.HumanSubjectSummaryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HumanSubjectSummaryServiceTest {

    private static final UUID ACTOR = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID WORKSPACE = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID SUBJECT = UUID.fromString("30000000-0000-4000-8000-000000000001");
    private static final UUID READABLE = UUID.fromString("40000000-0000-4000-8000-000000000001");
    private static final UUID HIDDEN = UUID.fromString("40000000-0000-4000-8000-000000000002");

    private PrincipalSessionReadService sessions;
    private NamedParameterJdbcTemplate jdbc;
    private AuditLogger audit;
    private HumanSubjectSummaryService service;

    @BeforeEach
    void setUp() {
        sessions = mock(PrincipalSessionReadService.class);
        jdbc = mock(NamedParameterJdbcTemplate.class);
        audit = mock(AuditLogger.class);
        service = new HumanSubjectSummaryService(sessions, jdbc, audit);
    }

    @Test
    void combinesPrivacySafeSessionsWithCountOnlyGovernanceSummaries() {
        when(sessions.readHuman(ACTOR.toString(), WORKSPACE, SUBJECT,
                PrincipalSessionReadService.MAX_LIMIT)).thenReturn(humanResponse());
        when(jdbc.queryForList(contains("FROM approval_requests"), any(MapSqlParameterSource.class)))
                .thenReturn(List.of(
                        Map.of("bucket", "pending", "total", 2L),
                        Map.of("bucket", "approved", "total", 3L),
                        Map.of("bucket", "rejected", "total", 1L)));
        when(jdbc.queryForList(contains("FROM workspace_tasks"), any(MapSqlParameterSource.class)))
                .thenReturn(List.of(
                        Map.of("bucket", "pending", "total", 4L),
                        Map.of("bucket", "in_progress", "total", 2L),
                        Map.of("bucket", "completed", "total", 5L)));
        when(jdbc.queryForList(contains("FROM decision_records"), any(MapSqlParameterSource.class)))
                .thenReturn(List.of(
                        Map.of("bucket", "allow", "total", 2L),
                        Map.of("bucket", "deny", "total", 1L),
                        Map.of("bucket", "defer", "total", 3L)));

        HumanSubjectSummaryService.Summary summary =
                service.read(ACTOR, WORKSPACE, SUBJECT);

        assertEquals(new PrincipalSessionReadService.HumanCounts(2, 1, 1),
                summary.sessions().counts());
        assertEquals(2, summary.sessions().sessions().size());
        assertEquals("readable title", summary.sessions().sessions().get(0).title());
        assertTrue(summary.sessions().sessions().get(0).readable());
        assertNull(summary.sessions().sessions().get(1).title());
        assertFalse(summary.sessions().sessions().get(1).readable());
        assertEquals(new HumanSubjectSummaryService.ApprovalCounts(6, 2, 3, 1, 0),
                summary.approvals());
        assertEquals(new HumanSubjectSummaryService.TaskCounts(11, 4, 2, 5), summary.tasks());
        assertEquals(new HumanSubjectSummaryService.DecisionCounts(6, 2, 1, 3),
                summary.decisions());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(ACTOR.toString()), eq(WORKSPACE.toString()),
                eq("human_subject_summary_read"), eq("user"), eq(SUBJECT.toString()),
                detail.capture());
        assertTrue(detail.getValue().contains("sessions=2"));
        assertTrue(detail.getValue().contains("readable=1"));
        assertTrue(detail.getValue().contains("redacted=1"));
        assertFalse(detail.getValue().contains("readable title"));
        assertFalse(detail.getValue().contains("prompt"));
        assertFalse(detail.getValue().contains("tool result"));
    }

    @Test
    void refusesUnauthenticatedCallersBeforeReadingAnything() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> service.read(null, WORKSPACE, SUBJECT));
        assertEquals("AUTHORIZATION_REQUIRED", error.getCode());
    }

    private static PrincipalSessionReadService.HumanResponse humanResponse() {
        Instant now = Instant.parse("2026-12-08T10:00:00Z");
        return new PrincipalSessionReadService.HumanResponse(WORKSPACE, SUBJECT,
                new PrincipalSessionReadService.HumanCounts(2, 1, 1),
                List.of(
                        new PrincipalSessionReadService.Row(READABLE, "readable title", true,
                                false, "OWNER", "standard", null, null, now, now),
                        new PrincipalSessionReadService.Row(HIDDEN, null, false, false,
                                "MEMBER", "spawn", null, null, now, now)),
                false, PrincipalSessionReadService.MAX_LIMIT);
    }
}
