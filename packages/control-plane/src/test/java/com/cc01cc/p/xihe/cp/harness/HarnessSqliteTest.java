package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessSqliteTest {

    @TempDir
    Path temp;

    @Test
    void readsLongColumnNamesAndBoundedValuesFromASpacedPath() throws Exception {
        Path directory = Files.createDirectories(temp.resolve("path with spaces"));
        Path db = directory.resolve("fixture.db");
        HarnessSqliteFixture.create(db,
                "CREATE TABLE sample (id INTEGER, score REAL, label TEXT, payload BLOB)",
                "INSERT INTO sample VALUES (42, 1.5, 'hello', X'00FF')");
        String alias = "column_" + "x".repeat(600);

        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(db)) {
            List<Map<String, Object>> rows = database.query(
                    "SELECT id AS " + alias + ", score, label, payload FROM sample");

            assertEquals(1, rows.size());
            assertEquals(42L, rows.getFirst().get(alias));
            assertEquals(1.5, rows.getFirst().get("score"));
            assertEquals("hello", rows.getFirst().get("label"));
            assertArrayEquals(new byte[] {0, (byte) 0xFF},
                    (byte[]) rows.getFirst().get("payload"));
        }
    }

    @Test
    void enforcesReadOnlyModeAndQueryOnly() throws Exception {
        Path db = temp.resolve("readonly.db");
        HarnessSqliteFixture.create(db, "CREATE TABLE sample (id INTEGER)");

        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(db)) {
            assertEquals(1L, database.query("PRAGMA query_only").getFirst().values().iterator().next());
            IOException error = assertThrows(IOException.class,
                    () -> database.query(
                            "INSERT INTO sample (id) VALUES (1) RETURNING id"));
            assertTrue(error.getMessage().toLowerCase().contains("readonly"),
                    error.getMessage());
        }
    }

    @Test
    void reportsMissingTablesAndLongDatabaseErrors() throws Exception {
        Path db = temp.resolve("empty.db");
        HarnessSqliteFixture.create(db);

        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(db)) {
            IOException missing = assertThrows(IOException.class,
                    () -> database.query("SELECT * FROM missing_table"));
            assertTrue(missing.getMessage().contains("missing_table"));

            String table = "missing_" + "x".repeat(5_000);
            IOException longError = assertThrows(IOException.class,
                    () -> database.query("SELECT * FROM " + table));
            assertTrue(longError.getMessage().contains(table));
        }
    }

    @Test
    void closesTheReadOnlyConnection() throws Exception {
        Path db = temp.resolve("closed.db");
        HarnessSqliteFixture.create(db, "CREATE TABLE sample (id INTEGER)");
        HarnessSqlite.Database database = HarnessSqlite.openReadOnly(db);

        database.close();

        IOException error = assertThrows(IOException.class,
                () -> database.query("SELECT * FROM sample"));
        assertEquals("SQLite connection is closed", error.getMessage());
    }
}
