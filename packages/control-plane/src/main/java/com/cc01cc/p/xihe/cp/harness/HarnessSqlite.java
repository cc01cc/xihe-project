package com.cc01cc.p.xihe.cp.harness;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteJDBCLoader;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only SQLite access through the bundled sqlite-jdbc driver.
 *
 * <p>The importer opens arbitrary historical harness stores only. Both the
 * SQLite URI ({@code mode=ro}) and {@code PRAGMA query_only=ON} enforce that
 * contract; there is no writable fallback. The bundled Windows/Linux natives
 * remove the old dependency on {@code winsqlite3.dll} or {@code libsqlite3.so}.
 */
final class HarnessSqlite {

    private static final int BUSY_TIMEOUT_MILLIS = 3_000;

    private HarnessSqlite() {
    }

    static boolean available() {
        try {
            Class.forName("org.sqlite.JDBC");
            return SQLiteJDBCLoader.initialize();
        } catch (Throwable error) {
            return false;
        }
    }

    static String unavailableReason() {
        return "SQLITE_DRIVER_UNAVAILABLE";
    }

    static Database openReadOnly(Path path) throws IOException {
        if (!available()) {
            throw new IOException(unavailableReason());
        }
        if (path == null) {
            throw new IOException("SQLite source path is empty");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute)
                || !Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("SQLite source is not a regular file");
        }
        return Database.open(absolute);
    }

    static final class Database implements AutoCloseable {

        private final Connection connection;
        private boolean closed;

        private Database(Connection connection) {
            this.connection = connection;
        }

        List<Map<String, Object>> query(String sql, Object... parameters) throws IOException {
            if (closed) {
                throw new IOException("SQLite connection is closed");
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, parameters);
                try (ResultSet results = statement.executeQuery()) {
                    ResultSetMetaData metadata = results.getMetaData();
                    int columns = metadata.getColumnCount();
                    String[] names = new String[columns];
                    for (int index = 0; index < columns; index++) {
                        names[index] = metadata.getColumnName(index + 1);
                    }
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (results.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int index = 0; index < columns; index++) {
                            row.put(names[index], value(results, index + 1));
                        }
                        rows.add(row);
                    }
                    return List.copyOf(rows);
                }
            } catch (SQLException error) {
                throw new IOException("SQLite query failed: " + detail(error), error);
            }
        }

        private static void bind(PreparedStatement statement, Object[] parameters)
                throws SQLException {
            if (parameters == null) {
                return;
            }
            for (int index = 0; index < parameters.length; index++) {
                Object value = parameters[index];
                int position = index + 1;
                if (value == null) {
                    statement.setNull(position, java.sql.Types.NULL);
                } else if (value instanceof Integer || value instanceof Long
                        || value instanceof Short || value instanceof Byte) {
                    statement.setLong(position, ((Number) value).longValue());
                } else if (value instanceof Number number) {
                    statement.setDouble(position, number.doubleValue());
                } else {
                    statement.setString(position, String.valueOf(value));
                }
            }
        }

        private static Object value(ResultSet results, int column) throws SQLException {
            Object value = results.getObject(column);
            if (value == null || value instanceof String || value instanceof byte[]) {
                return value;
            }
            if (value instanceof Integer || value instanceof Long
                    || value instanceof Short || value instanceof Byte) {
                return ((Number) value).longValue();
            }
            if (value instanceof Float || value instanceof Double
                    || value instanceof BigDecimal) {
                return ((Number) value).doubleValue();
            }
            return value;
        }

        private static String detail(SQLException error) {
            String message = error.getMessage();
            return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
        }

        private static Database open(Path path) throws IOException {
            SQLiteConfig config = new SQLiteConfig();
            config.setReadOnly(true);
            config.setExplicitReadOnly(true);
            config.setOpenMode(SQLiteOpenMode.OPEN_URI);
            config.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
            String url = "jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro";
            Connection connection = null;
            try {
                connection = DriverManager.getConnection(url, config.toProperties());
                try (Statement statement = connection.createStatement()) {
                    statement.execute("PRAGMA query_only=ON");
                }
                return new Database(connection);
            } catch (SQLException error) {
                closeAfterFailure(connection);
                throw new IOException(
                        "Could not open SQLite source: " + detail(error), error);
            }
        }

        private static void closeAfterFailure(Connection connection) {
            if (connection == null) {
                return;
            }
            try {
                connection.close();
            } catch (SQLException error) {
                throw new IllegalStateException("Could not close failed SQLite connection", error);
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                connection.close();
            } catch (SQLException error) {
                throw new IOException("Could not close SQLite source", error);
            }
        }
    }
}
