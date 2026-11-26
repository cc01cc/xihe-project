package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1238 (B5): the principal dimension of the audit read model, asserted on the <b>SQL text</b>.
 *
 * <p>The card's requirement ③/反证 2 is "the filter happens in the WHERE clause, never as a
 * post-filter". A behavioural test cannot distinguish the two — both return the same page — so the
 * only honest instrument is the generated predicate itself. The end-to-end counts are covered by
 * {@link AuditPrincipalAggregateIntegrationTest} against a real PostgreSQL schema.</p>
 */
class AuditReadServiceTest {

    private static final String USER = "11111111-1111-1111-1111-111111111111";
    private static final UUID PRINCIPAL = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void principalFilterIsASqlPredicateAndedWithTheOwnerScope() {
        AuditReadService.ListFilter filter =
                AuditReadService.listWhere(USER, null, null, PRINCIPAL, null, null);

        assertTrue(filter.where().startsWith(" WHERE "), filter.where());
        assertTrue(filter.where().contains("v.user_id = ?"),
                "the owner scope must always be present: " + filter.where());
        assertTrue(filter.where().contains(
                        "EXISTS (SELECT 1 FROM chat_runs cr WHERE cr.id = v.run_id"
                                + " AND cr.agent_principal_id = ?)"),
                "the principal axis must be a correlated predicate, not a Java-side filter: "
                        + filter.where());
        assertTrue(filter.where().contains(" AND "), "the two axes must be ANDed: " + filter.where());
        assertEquals(2, filter.params().size(), String.valueOf(filter.params()));
        assertEquals(UUID.fromString(USER), filter.params().get(0),
                "owner first: a principal filter cannot precede or replace the owner predicate");
        assertEquals(PRINCIPAL, filter.params().get(1));

        /* The evidence file quotes this line: it IS the filter, so it is printed rather than
         * paraphrased into a README. */
        System.out.println("task-1238 generated WHERE (principalId set):" + filter.where());
        System.out.println("task-1238 bound params (principalId set): " + filter.params());
    }

    @Test
    void withoutPrincipalIdNoPrincipalColumnAppearsInThePredicate() {
        AuditReadService.ListFilter filter =
                AuditReadService.listWhere(USER, null, null, null, "chat_run", "succeeded");

        assertFalse(filter.where().contains("agent_principal_id"),
                "the principal axis must be opt-in: " + filter.where());
        assertEquals(List.of(UUID.fromString(USER), "chat_run", "succeeded"), filter.params());
    }

    @Test
    void parameterOrderFollowsTheClauseOrderWhenEveryScopeIsSet() {
        UUID session = UUID.fromString("33333333-3333-3333-3333-333333333333");
        UUID workspace = UUID.fromString("44444444-4444-4444-4444-444444444444");

        AuditReadService.ListFilter filter = AuditReadService.listWhere(USER, session.toString(),
                workspace, PRINCIPAL, "mcp_invocation", "completed");

        assertEquals(List.of(UUID.fromString(USER), session, workspace, PRINCIPAL,
                "mcp_invocation", "completed"), filter.params());
        int cursor = -1;
        for (String clause : List.of("v.user_id = ?", "v.session_id = ?", "v.workspace_id = ?",
                "EXISTS (SELECT 1 FROM chat_runs cr", "v.type = ?", "v.status = ?")) {
            int at = filter.where().indexOf(clause);
            assertTrue(at > cursor, "clause missing or out of order (" + clause + "): " + filter.where());
            cursor = at;
        }
    }

    @Test
    void invertedWindowIsRejectedBeforeAnyQueryRuns() {
        AuditReadService service = new AuditReadService(null, null, null, null, null, null, null,
                null, null);

        CpApiException error = assertThrows(CpApiException.class, () -> service.principalSummary(
                USER, null, Instant.parse("2026-11-27T02:00:00Z"),
                Instant.parse("2026-11-27T01:00:00Z"), 50));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertEquals("INVALID_REQUEST", error.getCode());
        assertInstanceOf(CpApiException.class, error);
    }
}
