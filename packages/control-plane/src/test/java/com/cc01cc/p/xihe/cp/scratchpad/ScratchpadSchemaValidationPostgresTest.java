package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1800: pins the ScratchpadNote mapping to the migrated PostgreSQL schema.
 *
 * <p>The full application context cannot be the first line of defence here: a
 * mapping error in any unrelated entity prevents Hibernate from reaching this
 * table. This test therefore validates only ScratchpadNote against the real
 * Flyway-migrated database, so a ttl_days regression is isolated and reported
 * without depending on other lanes.</p>
 */
class ScratchpadSchemaValidationPostgresTest {

    @Test
    void hibernateValidateAcceptsMigratedScratchpadSchema() throws Exception {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.migratedDatabase("scratchpad_schema");

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password())) {
            DatabaseMetaData metadata = connection.getMetaData();
            try (ResultSet columns = metadata.getColumns(
                    null, "public", "scratchpad_notes", "ttl_days")) {
                assertTrue(columns.next(), "scratchpad_notes.ttl_days must exist");
                assertEquals(Types.SMALLINT, columns.getInt("DATA_TYPE"),
                        "ttl_days must stay SMALLINT; ScratchpadNote uses short");
            }
        }

        Configuration configuration = new Configuration();
        configuration.addAnnotatedClass(ScratchpadNote.class);
        configuration.setProperty("hibernate.connection.driver_class",
                TestDatabaseProvider.driverClassName());
        configuration.setProperty("hibernate.connection.url", database.jdbcUrl());
        configuration.setProperty("hibernate.connection.username", database.username());
        configuration.setProperty("hibernate.connection.password", database.password());
        configuration.setProperty("hibernate.dialect",
                "org.hibernate.dialect.PostgreSQLDialect");
        configuration.setProperty("hibernate.hbm2ddl.auto", "validate");
        configuration.setProperty("hibernate.type.json_format_mapper",
                "org.hibernate.type.format.jackson.JacksonJsonFormatMapper");

        try (SessionFactory ignored = configuration.buildSessionFactory()) {
            // buildSessionFactory runs Hibernate's validate action for ScratchpadNote only.
        }
    }
}
