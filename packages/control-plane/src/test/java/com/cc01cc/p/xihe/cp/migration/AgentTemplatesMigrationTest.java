package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1914: V280 must move `agent-config` presets+templates into the two tables and remove the
 * retired document keys. This suite reads the real migrated PostgreSQL template, so it proves the
 * SQL itself rather than a test fixture.
 */
class AgentTemplatesMigrationTest extends AbstractReusableIntegrationTest {

    @Autowired private JdbcTemplate jdbc;

    @Test
    void agentTemplateTablesExistWithTheExpectedShape() {
        assertEquals(2, count("""
                SELECT count(*) FROM information_schema.tables
                 WHERE table_schema = 'public'
                   AND table_name IN ('agent_templates', 'agent_template_presets')
                """), "both template tables must exist");
        assertEquals(1, count("""
                SELECT count(*) FROM information_schema.columns
                 WHERE table_name = 'agent_templates' AND column_name = 'trigger_subscriptions'
                """), "guard templates need the readable subscription projection");
        assertEquals(1, count("""
                SELECT count(*) FROM information_schema.columns
                 WHERE table_name = 'agent_principals' AND column_name = 'cloned_from_principal_id'
                """), "clone provenance must be a real column, not only a snapshot key");
        assertEquals(0, count("""
                SELECT count(*) FROM config
                 WHERE domain = 'agent-config' AND config_key IN ('presets', 'templates')
                """), "the retired document keys must be removed, not duplicated");
    }

    @Test
    void systemGuardTemplatesLandInTheTable() {
        List<String> ids = jdbc.queryForList("""
                SELECT id::text FROM agent_templates
                 WHERE category = 'system'
                 ORDER BY id
                """, String.class);
        assertTrue(ids.containsAll(List.of(
                "00000000-0000-4000-8000-0000000000c1",
                "00000000-0000-4000-8000-0000000000c2",
                "00000000-0000-4000-8000-0000000000c3",
                "00000000-0000-4000-8000-0000000000c4")),
                "the four V276 guard seeds must survive the move");
        assertEquals(0, count("""
                SELECT count(*) FROM agent_templates
                 WHERE category IS NOT NULL AND template_kind IS NULL
                """), "a system category without a kind would be an untyped guard");
    }

    @Test
    void templatePresetReferenceStaysWithinTheSameScope() {
        assertEquals(0, count("""
                SELECT count(*) FROM agent_templates t
                 WHERE NOT EXISTS (
                     SELECT 1 FROM agent_template_presets p
                      WHERE p.scope = t.scope
                        AND p.scope_id IS NOT DISTINCT FROM t.scope_id
                        AND p.preset_id = t.preset_id
                 )
                """), "every template must resolve its preset in its own scope");
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }
}
