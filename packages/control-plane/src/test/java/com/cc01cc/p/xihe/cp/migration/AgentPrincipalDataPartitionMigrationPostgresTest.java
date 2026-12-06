package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentPrincipalDataPartitionMigrationPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("agentpartition263");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    }

    @Test
    void existingPrincipalsReceiveSafeDefaultsAndInvalidValuesAreRejected() {
        UUID userId = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'hash', ?, 'ACTIVE')",
                userId, "partition-" + userId + "@test.local",
                "partition-" + userId.toString().substring(0, 8));
        jdbc.update("INSERT INTO agent_principals"
                        + " (id, name, created_by_user_id, agent_owner_user_id, created_at)"
                        + " VALUES (?, ?, ?, ?, now())",
                principalId, "partition-agent", userId, userId);

        assertEquals("principal", jdbc.queryForObject(
                "SELECT data_partition FROM agent_principals WHERE id = ?",
                String.class, principalId));
        assertEquals("owner_metadata_only", jdbc.queryForObject(
                "SELECT content_visibility_policy FROM agent_principals WHERE id = ?",
                String.class, principalId));
        UUID auditId = UUID.randomUUID();
        UUID actingUserId = UUID.randomUUID();
        jdbc.update("INSERT INTO audit_logs (id, on_behalf_of_user_id, action)"
                        + " VALUES (?, ?, 'acting_user_audit_probe')",
                auditId, actingUserId);
        assertEquals(actingUserId, jdbc.queryForObject(
                "SELECT on_behalf_of_user_id FROM audit_logs WHERE id = ?",
                UUID.class, auditId));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE agent_principals SET data_partition = 'invalid' WHERE id = ?", principalId));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE agent_principals SET content_visibility_policy = 'invalid' WHERE id = ?",
                principalId));
    }
}
