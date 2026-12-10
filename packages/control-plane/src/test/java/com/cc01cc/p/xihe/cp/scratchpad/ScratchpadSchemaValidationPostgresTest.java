package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-2006/task-2010: pins {@link ScratchpadNotebook} to the migrated PostgreSQL schema.
 *
 * <p>The full application context cannot be the first line of defence here: an unrelated entity
 * mapping error would prevent Hibernate from reaching this table. This test therefore validates
 * only the notebook entity against the real Flyway-migrated database, so a ttl_days or revision
 * regression is isolated and reported without depending on another lane. It also asserts that the
 * retired multi-note table is gone rather than left behind as a hidden compatibility path.</p>
 */
class ScratchpadSchemaValidationPostgresTest {

    @Test
    void hibernateValidateAcceptsMigratedNotebookSchema() throws Exception {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.migratedDatabase("scratchpad_notebook_schema");

        try (Connection connection = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password())) {
            DatabaseMetaData metadata = connection.getMetaData();
            try (ResultSet columns = metadata.getColumns(
                    null, "public", "scratchpad_notebooks", "ttl_days")) {
                assertTrue(columns.next(), "scratchpad_notebooks.ttl_days must exist");
                assertEquals(Types.SMALLINT, columns.getInt("DATA_TYPE"),
                        "ttl_days must stay SMALLINT; ScratchpadNotebook uses short");
            }
            try (ResultSet columns = metadata.getColumns(
                    null, "public", "scratchpad_notebooks", "body_markdown")) {
                assertTrue(columns.next(), "scratchpad_notebooks.body_markdown must exist");
                assertTrue(columns.getInt("DATA_TYPE") == Types.LONGVARCHAR
                                || columns.getInt("DATA_TYPE") == Types.VARCHAR,
                        "body_markdown must stay a text column");
                assertEquals("NO", columns.getString("IS_NULLABLE"));
            }
            try (ResultSet retired = metadata.getTables(
                    null, "public", "scratchpad_notes", null)) {
                assertFalse(retired.next(),
                        "the retired multi-note table must not survive V268");
            }
        }

        Configuration configuration = new Configuration();
        configuration.addAnnotatedClass(ScratchpadNotebook.class);
        configuration.addAnnotatedClass(ScratchpadContainer.class);
        configuration.setProperty("hibernate.connection.driver_class",
                TestDatabaseProvider.driverClassName());
        configuration.setProperty("hibernate.connection.url", database.jdbcUrl());
        configuration.setProperty("hibernate.connection.username", database.username());
        configuration.setProperty("hibernate.connection.password", database.password());
        configuration.setProperty("hibernate.dialect",
                "org.hibernate.dialect.PostgreSQLDialect");
        configuration.setProperty("hibernate.hbm2ddl.auto", "validate");

        try (SessionFactory ignored = configuration.buildSessionFactory()) {
            // buildSessionFactory runs Hibernate's validate action for ScratchpadNotebook only.
        }
    }
}
