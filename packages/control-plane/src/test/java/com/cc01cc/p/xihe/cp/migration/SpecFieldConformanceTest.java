package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class SpecFieldConformanceTest extends AbstractReusableIntegrationTest {
    private static final Pattern QUOTED_VALUE = Pattern.compile("'([^']+)'");
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Value("${spring.jpa.hibernate.ddl-auto}")
    private String ddlAuto;
    @Test
    void grantsColumnsSourceVocabularyAndDefaultIndexConformToSpec31() {
        for (String column : new String[]{"granter_type", "granter_id", "subject_type", "subject_id",
                "permissions", "source", "role_name", "template_name", "created_at", "read_state",
                "scope_type", "scope_id"}) {
            assertEquals(1, columnCount("grants", column),
                    "spec §3.1 grants must expose column: " + column);
        }
        assertEquals("jsonb", columnInfo("grants", "permissions", "data_type"),
                "spec §3.1: permissions is a JSONB atom array");
        assertEquals("timestamp with time zone", columnInfo("grants", "created_at", "data_type"),
                "spec §3.1: created_at is a timestamp column");
        assertEquals(Set.of("assigned", "spawn", "template", "credential_binding", "agent_default",
                        "plugin_binding"),
                checkAllowedValues("ck_grants_source"),
                "V186: GrantSources.WRITABLE_SOURCES — assigned replaced the retired preset");
        assertNull(indexDefinition("uq_grants_default_subject"),
                "V38's default fence is dropped by V88 (its rows became role rows)");
        assertNull(indexDefinition("uq_grants_direct_subject"),
                "V65's direct fence is dropped by V88 (agent rows became credential bindings)");
        assertNotNull(indexDefinition("uq_grants_role_atom"),
                "role materialization needs its scoped per-atom partial unique index");
        assertNotNull(indexDefinition("uq_grants_credential_binding_subject"),
                "PLAN-0610 keeps V65's one-row-per-subject fence under the new source name");
        assertNotNull(indexDefinition("uq_grants_agent_default_subject"),
                "the frozen agent snapshot keeps the V38-style single-row fence");
    }
    @Test
    void sessionsProvenanceKindAndPrincipalColumnsConformToSpec32() {
        for (String column : new String[]{"spawned_from_session_id", "spawned_from_run_id",
                "spawned_at", "kind"}) {
            assertEquals(1, columnCount("sessions", column),
                    "spec §3.2 sessions must expose column: " + column);
        }
        assertEquals(0, columnCount("sessions", "agent_principal_id"),
                "PLAN-0689 V133: identity moved to session_participants.PRIMARY; the column must be gone");
        for (String column : new String[]{"spawned_from_session_id", "spawned_from_run_id",
                "spawned_at", "kind"}) {
            assertEquals("YES", columnInfo("sessions", column, "is_nullable"),
                    "spec §3.2: root Sessions keep " + column + " NULL, so the column stays nullable");
        }
        assertEquals(Set.of("spawn", "fork"), checkAllowedValues("ck_sessions_kind"),
                "spec §3.2: kind ∈ {spawn, fork} — exactly two values, no extras");
    }
    @Test
    void chatRunsOriginWaitingLinkAndTerminalConformToSpec33() {
        assertEquals(1, columnCount("chat_runs", "origin"),
                "spec §3.3: chat_runs.origin must exist");
        assertEquals("NO", columnInfo("chat_runs", "origin", "is_nullable"),
                "spec §3.3: every run carries its origin once the V39 backfill has run");
        assertEquals(Set.of("user_submission", "spawn", "scheduled"), checkAllowedValues("ck_chat_runs_origin"),
                "spec §3.3 + PLAN-0489 #7: origin ∈ {user_submission, spawn, scheduled} — exactly three values, no extras");
        assertEquals("uuid", columnInfo("chat_runs", "waiting_on_run_id", "data_type"),
                "spec §3.3: the waiting link is chat_runs.waiting_on_run_id");
        assertEquals("YES", columnInfo("chat_runs", "waiting_on_run_id", "is_nullable"),
                "spec §3.3: the waiting link is nullable (cleared inside the terminal transaction)");
        assertEquals("uuid", columnInfo("chat_runs", "waiting_tool_call_id", "data_type"),
                "spec §3.3: the waiting tool-call link is UUID-valued");
        assertEquals("YES", columnInfo("chat_runs", "waiting_tool_call_id", "is_nullable"));
        assertEquals(4, waitingKeyColumnCount("chat_runs"),
                "spec §3.3 + V191: ChatRun carries the parent/tool-call waiting keys and the "
                        + "spawn-join child/tool-call waiting keys");
        assertEquals(1, columnCount("chat_runs", "parent_run_id"),
                "spec provenance: chat_runs.parent_run_id must exist (PLAN-0630 D30-02)");
        assertEquals("uuid", columnInfo("chat_runs", "parent_run_id", "data_type"),
                "spec provenance: the wake edge is UUID-valued");
        assertEquals("YES", columnInfo("chat_runs", "parent_run_id", "is_nullable"),
                "spec provenance: root runs keep parent_run_id NULL");
        assertNotNull(indexDefinition("idx_chat_runs_parent_run"),
                "spec provenance: the wake edge keeps a partial lookup index");
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_constraint WHERE conname = "
                                + "'ck_chat_runs_parent_run_not_self' AND contype = 'c'",
                        Integer.class),
                "spec provenance: the wake edge fences the self-reference at the DB level");
        assertEquals("timestamp with time zone", columnInfo("chat_runs", "terminal_at", "data_type"),
                "the baseline (formerly V44) provides chat_runs.terminal_at");
        assertEquals("YES", columnInfo("chat_runs", "terminal_at", "is_nullable"),
                "the baseline leaves terminal_at NULL until the unified terminal transaction writes it");
    }
    @Test
    void hibernateValidateModeIsExercisedAgainstTheFlywayMigratedSchema() {
        assertEquals("validate", ddlAuto,
                "the suite boots Hibernate with ddl-auto=validate, so schema drift fails context startup");
        assertNotNull(entityManagerFactory,
                "the JPA bootstrap ran against the Testcontainers database — that boot is when "
                        + "Hibernate performs schema validation");
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true",
                        Integer.class),
                "the validated schema is the Flyway-managed baseline");
    }
    private int columnCount(String table, String column) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
                Integer.class, table, column);
        return count == null ? 0 : count;
    }
    private String columnInfo(String table, String column, String property) {
        List<String> values = jdbcTemplate.queryForList(
                "SELECT " + property + " FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
                String.class, table, column);
        return values.isEmpty() ? null : values.get(0);
    }
    private String indexDefinition(String indexName) {
        List<String> definitions = jdbcTemplate.queryForList(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?",
                String.class, indexName);
        return definitions.isEmpty() ? null : definitions.get(0);
    }
    private Set<String> checkAllowedValues(String constraintName) {
        List<String> definitions = jdbcTemplate.queryForList(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class, constraintName);
        if (definitions.isEmpty()) {
            throw new AssertionError("missing CHECK constraint: " + constraintName);
        }
        Set<String> values = new LinkedHashSet<>();
        Matcher matcher = QUOTED_VALUE.matcher(definitions.get(0));
        while (matcher.find()) {
            values.add(matcher.group(1));
        }
        return values;
    }
    private int waitingKeyColumnCount(String table) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name LIKE '%waiting%'",
                Integer.class, table);
        return count == null ? 0 : count;
    }
}
