package com.cc01cc.p.xihe.cp.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/** Test-only SQLite writer used to build tiny read-only adapter fixtures. */
final class HarnessSqliteFixture {

    private HarnessSqliteFixture() {
    }

    static void create(Path path, String... statements) throws Exception {
        Path absolute = path.toAbsolutePath().normalize();
        Files.createDirectories(absolute.getParent());
        try (Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:" + absolute)) {
            try (Statement statement = connection.createStatement()) {
                for (String sql : statements) {
                    statement.execute(sql);
                }
            }
        }
    }

    static String q(String value) {
        return "'" + (value == null ? "" : value.replace("'", "''")) + "'";
    }
}
