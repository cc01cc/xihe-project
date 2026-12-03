package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderConnectionProfileMigrationPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateLegacyRowThenV244() {
        database = TestDatabaseProvider.emptyDatabase("provider1833");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("243"))
                .load()
                .migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));

        UUID connectionId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO provider_connections
                    (id, owner_type, owner_id, provider_id, label, base_url, enabled,
                     status, model_discovery, revision, connection_key, api_type_id,
                     api_type_version)
                VALUES (?, 'USER', ?, 'deepseek', 'Legacy profile',
                        'https://api.deepseek.com/v1', true, 'UNVERIFIED',
                        'remote-models', 1, 'legacy', 'openai-chat-completions', 1)
                """, connectionId, UUID.randomUUID().toString());

        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void backfillsLegacyProfileAllowsAutoDiscoveryAndCascades() {
        assertEquals("legacy", jdbc.queryForObject("""
                SELECT profile_json->'endpoint'->>'mode'
                  FROM provider_connection_profiles
                """, String.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT profile_version FROM provider_connection_profiles LIMIT 1
                """, Integer.class));

        jdbc.update("""
                UPDATE provider_connections
                   SET model_discovery = 'auto'
                 WHERE connection_key = 'legacy'
                """);
        assertEquals("auto", jdbc.queryForObject("""
                SELECT model_discovery FROM provider_connections
                 WHERE connection_key = 'legacy'
                """, String.class));
        assertThrows(DataAccessException.class, () -> jdbc.update("""
                UPDATE provider_connection_profiles SET profile_json = '[]'::jsonb
                """));

        UUID connectionId = jdbc.queryForObject("""
                SELECT id FROM provider_connections WHERE connection_key = 'legacy'
                """, UUID.class);
        jdbc.update("DELETE FROM provider_connections WHERE id = ?", connectionId);
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM provider_connection_profiles WHERE connection_id = ?
                """, Integer.class, connectionId));
    }

    @Test
    void hibernateBootstrapsTheProfileEntityAgainstV244() {
        Configuration configuration = new Configuration();
        configuration.addAnnotatedClass(ProviderConnectionProfileEntity.class);
        configuration.setProperty("hibernate.connection.driver_class",
                "org.postgresql.Driver");
        configuration.setProperty("hibernate.connection.url", database.jdbcUrl());
        configuration.setProperty("hibernate.connection.username", database.username());
        configuration.setProperty("hibernate.connection.password", database.password());
        configuration.setProperty("hibernate.dialect",
                "org.hibernate.dialect.PostgreSQLDialect");
        configuration.setProperty("hibernate.hbm2ddl.auto", "validate");
        try (SessionFactory ignored = configuration.buildSessionFactory()) {
            // A successful startup proves SMALLINT profile_version maps to the entity.
        }
    }
}
