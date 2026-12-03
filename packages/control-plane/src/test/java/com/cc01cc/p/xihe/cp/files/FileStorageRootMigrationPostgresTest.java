package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FileStorageRootMigrationPostgresTest {

    @Test
    void v245_backfills_old_rows_to_default_and_scopes_uniqueness_to_root_and_key() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("file1818rootmigration");
        Flyway before = Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("244"))
                .load();
        before.migrate();
        DataSource dataSource = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String oldSha = "a".repeat(64);
        String oldKey = "aa/aa/" + oldSha;
        jdbc.update("INSERT INTO blob_objects"
                        + " (id, sha256, size_bytes, storage_backend, storage_key,"
                        + " storage_format, status, created_at)"
                        + " VALUES (?, ?, 1, 'local', ?, 1, 'committed', NOW())",
                UUID.randomUUID(), oldSha, oldKey);

        Flyway after = Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load();
        after.migrate();

        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID, jdbc.queryForObject(
                "SELECT storage_root_id FROM blob_objects WHERE sha256 = ?",
                String.class, oldSha));

        String secondSha = "b".repeat(64);
        jdbc.update("INSERT INTO blob_objects"
                        + " (id, sha256, size_bytes, storage_backend, storage_root_id,"
                        + " storage_key, storage_format, status, created_at)"
                        + " VALUES (?, ?, 1, 'local', 'secondary', ?, 1, 'committed', NOW())",
                UUID.randomUUID(), secondSha, oldKey);
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM blob_objects WHERE storage_key = ?",
                Integer.class, oldKey));

        String thirdSha = "c".repeat(64);
        String thirdKey = "cc/cc/" + thirdSha;
        jdbc.update("INSERT INTO blob_objects"
                        + " (id, sha256, size_bytes, storage_backend, storage_key,"
                        + " storage_format, status, created_at)"
                        + " VALUES (?, ?, 1, 'local', ?, 1, 'committed', NOW())",
                UUID.randomUUID(), thirdSha, thirdKey);
        assertEquals(BlobStorageRoot.DEFAULT_ROOT_ID, jdbc.queryForObject(
                "SELECT storage_root_id FROM blob_objects WHERE sha256 = ?",
                String.class, thirdSha));
    }
}
