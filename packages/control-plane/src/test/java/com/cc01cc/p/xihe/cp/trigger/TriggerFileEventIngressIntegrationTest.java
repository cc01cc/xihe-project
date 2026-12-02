package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceEventIngressService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** task-1713: durable file-event ingress is Workspace-scoped and needs no Session. */
class TriggerFileEventIngressIntegrationTest {

    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static RuntimeWorkspaceEventIngressService ingress;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("trigger1713");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        ingress = new RuntimeWorkspaceEventIngressService(
                new TriggerEventPublisher(new TriggerEventStore(jdbc)));
    }

    @BeforeEach
    void cleanTriggerRows() {
        jdbc.execute("TRUNCATE trigger_events CASCADE");
    }

    @Test
    void duplicateSourceEventIdIsOneFactWithoutASession() {
        UUID workspaceId = UUID.randomUUID();
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "file-event-workspace-" + workspaceId);
        String sourceEventId = UUID.randomUUID().toString();
        RuntimeWorkspaceEventIngressService.FileEvent event =
                new RuntimeWorkspaceEventIngressService.FileEvent(
                        sourceEventId, "root-b", "src/main.ts", "modified");

        UUID first = transaction.execute(status -> ingress.registerFileChanged(
                workspaceId.toString(), event));
        UUID second = transaction.execute(status -> ingress.registerFileChanged(
                workspaceId.toString(), event));

        assertNotNull(first);
        assertEquals(first, second);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_events", Integer.class));
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT event_key, type, source_kind, source_id, visibility,
                       payload->>'sourceEventId' AS source_event_id,
                       payload->>'rootId' AS root_id,
                       payload->>'path' AS event_path,
                       payload->>'changeType' AS change_type
                FROM trigger_events
                """);
        assertEquals("workspace.file.changed:" + sourceEventId, row.get("event_key"));
        assertEquals("workspace.file.changed", row.get("type"));
        assertEquals("file", row.get("source_kind"));
        assertEquals(sourceEventId, row.get("source_id"));
        assertEquals("workspace", row.get("visibility"));
        assertEquals(sourceEventId, row.get("source_event_id"));
        assertEquals("root-b", row.get("root_id"));
        assertEquals("src/main.ts", row.get("event_path"));
        assertEquals("modified", row.get("change_type"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sessions WHERE workspace_id = ?",
                Integer.class, workspaceId));
    }
}
