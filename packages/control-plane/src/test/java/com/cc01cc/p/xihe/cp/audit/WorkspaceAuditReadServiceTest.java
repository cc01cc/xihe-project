package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workspace governance-log predicates are asserted on the generated SQL text.
 *
 * <p>A behavioural test cannot prove that filtering happened in SQL rather than in Java, and the
 * scope exclusion is the security boundary of this read face. The real PostgreSQL/HTTP lane covers
 * counts and row selection; this test pins the predicate itself.</p>
 */
class WorkspaceAuditReadServiceTest {

    private static final UUID WORKSPACE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ACTOR = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant FROM = Instant.parse("2026-12-10T10:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-10T11:00:00Z");

    @Test
    void workspaceAndScopeAreAlwaysTheFirstPredicates() {
        WorkspaceAuditReadService.ListFilter filter =
                WorkspaceAuditReadService.listWhere(WORKSPACE, null, null, null, null);

        assertTrue(filter.where().startsWith(
                        " WHERE workspace_id = ? AND audit_scope IN ('workspace', 'unattributed')"),
                filter.where());
        assertEquals(List.of(WORKSPACE), filter.params());
    }

    @Test
    void actorMapsToUserIdAndEveryFilterStaysParameterized() {
        WorkspaceAuditReadService.ListFilter filter = WorkspaceAuditReadService.listWhere(
                WORKSPACE, "workspace_task_created", ACTOR, FROM, TO);

        assertEquals(List.of(
                        WORKSPACE,
                        "workspace_task_created",
                        ACTOR,
                        OffsetDateTime.ofInstant(FROM, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(TO, ZoneOffset.UTC)),
                filter.params());
        int cursor = -1;
        for (String clause : List.of("workspace_id = ?", "audit_scope IN",
                "action = ?", "user_id = ?", "created_at >= ?", "created_at < ?")) {
            int at = filter.where().indexOf(clause);
            assertTrue(at > cursor, "missing or out of order (" + clause + "): " + filter.where());
            cursor = at;
        }
        assertTrue(WorkspaceAuditReadService.ORDER_BY.contains("created_at DESC, id DESC"));
    }

    @Test
    void invertedWindowIsRejectedBeforeAnyQueryRuns() {
        WorkspaceAuditReadService service = new WorkspaceAuditReadService(null);

        CpApiException error = assertThrows(CpApiException.class, () -> service.list(
                WORKSPACE, null, null, TO, FROM, 0, 20));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertEquals("INVALID_REQUEST", error.getCode());
    }
}
