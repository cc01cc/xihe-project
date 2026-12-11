import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * PLAN-0632 M2-3: first-run bootstrap for the bundled PostgreSQL — role, database and the
 * {@code vector} extension, each step <b>verified with a real query over a real TCP connection</b>.
 *
 * <p>Why this exists instead of a shell script: the zonky payload is the <i>server-only</i> runtime
 * (PLAN-0632 D32-15). It has no {@code psql}, {@code pg_isready} or {@code pg_config}; packaging
 * adds only the pinned {@code pg_dump}/{@code pg_restore} tools for backup-v1. The only general SQL
 * client available on a clean machine is the JDBC driver we already ship for the control plane.
 * D32-13 also proves that
 * {@code postgres --single} exits 0 even when the SQL failed, which makes exit codes useless as a
 * signal — hence every step below is followed by a {@code SELECT} that must return a row.</p>
 *
 * <p>Idempotent by construction: it is safe to run on every start. "created" vs "verified" is what
 * the launcher logs, so the second run of an install reads as {@code verified}, not as work.</p>
 *
 * <p>Built at packaging time (not part of the Maven build): {@code javac DbBootstrap.java} into
 * {@code bootstrap/db-bootstrap.jar} next to the PostgreSQL JDBC driver.</p>
 *
 * <p>Exit codes: 0 = every step verified; 1 = a step failed (the message names the step);
 * 2 = bad arguments. The password is never printed.</p>
 */
public final class DbBootstrap {

    private static final String EXTENSION = "vector";
    private static final String LTREE_EXTENSION = "ltree";
    private static final String DEFAULT_BOOTSTRAP_ROLE = "xihe_bootstrap";
    private static final String MIGRATOR_ROLE = "xihe_migrator";
    private static final String APP_ROLE = "xihe_cp_app";
    private static final String MAINTENANCE_DB = "postgres";

    private DbBootstrap() {
    }

    public static void main(String[] args) {
        String host = "127.0.0.1";
        String port = "12634";
        String bootstrapUser = DEFAULT_BOOTSTRAP_ROLE;
        String bootstrapPassword = "";
        String migratorPassword = "";
        String appPassword = "";
        String database = "xihe";
        for (int index = 0; index < args.length; index++) {
            String arg = args[index];
            String value = index + 1 < args.length ? args[index + 1] : null;
            switch (arg) {
                case "--host" -> host = require(value, arg);
                case "--port" -> port = require(value, arg);
                case "--bootstrap-user" -> bootstrapUser = require(value, arg);
                case "--database" -> database = require(value, arg);
                default -> fail(2, "unknown argument " + arg);
            }
            index++;
        }
        bootstrapPassword = envOr(bootstrapPassword, "XIHE_BOOTSTRAP_PG_PASSWORD");
        migratorPassword = envOr(migratorPassword, "XIHE_MIGRATOR_PG_PASSWORD");
        appPassword = envOr(appPassword, "XIHE_CP_APP_PG_PASSWORD");
        requireSecret(bootstrapPassword, "XIHE_BOOTSTRAP_PG_PASSWORD");
        requireSecret(migratorPassword, "XIHE_MIGRATOR_PG_PASSWORD");
        requireSecret(appPassword, "XIHE_CP_APP_PG_PASSWORD");
        String base = "jdbc:postgresql://" + host + ":" + port + "/";
        try {
            bootstrapRolesAndDatabase(
                    base, bootstrapUser, bootstrapPassword, migratorPassword, appPassword, database);
            bootstrapDatabasePrivileges(
                    base, bootstrapUser, bootstrapPassword, database);
            verifyApplicationDatabase(base, appPassword, database);
        } catch (SQLException error) {
            fail(1, error.getClass().getSimpleName() + ": " + error.getMessage());
        }
        System.out.println("bootstrap: OK");
    }

    private static void bootstrapRolesAndDatabase(
            String base,
            String bootstrapUser,
            String bootstrapPassword,
            String migratorPassword,
            String appPassword,
            String database)
            throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                base + MAINTENANCE_DB, bootstrapUser, bootstrapPassword)) {
            connection.setAutoCommit(true);
            ensureRole(connection, MIGRATOR_ROLE, migratorPassword);
            ensureRole(connection, APP_ROLE, appPassword);
            requireRole(connection, MIGRATOR_ROLE);
            requireRole(connection, APP_ROLE);
            System.out.println("roles: " + MIGRATOR_ROLE + " + " + APP_ROLE + " verified");

            if (scalar(connection, "SELECT 1 FROM pg_database WHERE datname = ?", database) == null) {
                execute(connection, "CREATE DATABASE " + quoteIdentifier(database) + " OWNER "
                        + quoteIdentifier(MIGRATOR_ROLE));
                System.out.println("database: " + database + " created");
            } else {
                System.out.println("database: " + database + " verified");
            }
            execute(connection, "ALTER DATABASE " + quoteIdentifier(database) + " OWNER TO "
                    + quoteIdentifier(MIGRATOR_ROLE));
            requireScalar(connection, "database", "SELECT 1 FROM pg_database WHERE datname = ?", database);
        }
    }

    private static void bootstrapDatabasePrivileges(
            String base,
            String bootstrapUser,
            String bootstrapPassword,
            String database)
            throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                base + database, bootstrapUser, bootstrapPassword)) {
            connection.setAutoCommit(true);
            execute(connection, "CREATE EXTENSION IF NOT EXISTS " + EXTENSION);
            execute(connection, "CREATE EXTENSION IF NOT EXISTS " + LTREE_EXTENSION);
            requireExtension(connection, EXTENSION);
            requireExtension(connection, LTREE_EXTENSION);
            // Extension comments live here, not in V1: the bootstrap user owns the
            // extensions, while Flyway runs as the non-superuser migrator role.
            execute(connection, "COMMENT ON EXTENSION " + EXTENSION
                    + " IS 'vector data type and ivfflat and hnsw access methods'");
            execute(connection, "COMMENT ON EXTENSION " + LTREE_EXTENSION
                    + " IS 'data type for hierarchical tree-like structures'");

            execute(connection, "ALTER SCHEMA public OWNER TO " + quoteIdentifier(MIGRATOR_ROLE));
            execute(connection, "REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            execute(connection, "GRANT USAGE ON SCHEMA public TO " + quoteIdentifier(APP_ROLE));
            execute(connection, "REVOKE CREATE ON SCHEMA public FROM " + quoteIdentifier(APP_ROLE));
            execute(connection, "GRANT CREATE, USAGE ON SCHEMA public TO "
                    + quoteIdentifier(MIGRATOR_ROLE));
            execute(connection, "GRANT CONNECT ON DATABASE " + quoteIdentifier(database) + " TO "
                    + quoteIdentifier(MIGRATOR_ROLE) + ", " + quoteIdentifier(APP_ROLE));
            execute(connection, "ALTER DEFAULT PRIVILEGES FOR ROLE " + quoteIdentifier(MIGRATOR_ROLE)
                    + " IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO "
                    + quoteIdentifier(APP_ROLE));
            execute(connection, "ALTER DEFAULT PRIVILEGES FOR ROLE " + quoteIdentifier(MIGRATOR_ROLE)
                    + " IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO "
                    + quoteIdentifier(APP_ROLE));
            execute(connection, "ALTER DEFAULT PRIVILEGES FOR ROLE " + quoteIdentifier(MIGRATOR_ROLE)
                    + " IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO "
                    + quoteIdentifier(APP_ROLE));
            execute(connection, "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO "
                    + quoteIdentifier(APP_ROLE));
            execute(connection, "GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO "
                    + quoteIdentifier(APP_ROLE));
            execute(connection, "GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO "
                    + quoteIdentifier(APP_ROLE));
            requireScalar(connection, "migrator-ddl",
                    "SELECT CASE WHEN has_schema_privilege(?, 'public', 'CREATE') THEN 1 END",
                    MIGRATOR_ROLE);
            requireScalar(connection, "app-no-ddl",
                    "SELECT CASE WHEN NOT has_schema_privilege(?, 'public', 'CREATE') THEN 1 END",
                    APP_ROLE);
            System.out.println("grants: migrator owns public schema; cp app has DML only");
        }
    }

    private static void verifyApplicationDatabase(String base, String appPassword, String database)
            throws SQLException {
        try (Connection connection = DriverManager.getConnection(base + database, APP_ROLE, appPassword)) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT current_user, current_database(), 1")) {
                if (!result.next()) {
                    throw new SQLException("step=verify: SELECT returned no row");
                }
                if (!APP_ROLE.equals(result.getString(1))) {
                    throw new SQLException("step=verify: connected as " + result.getString(1)
                            + " instead of " + APP_ROLE);
                }
                System.out.println("verify: connected as " + result.getString(1) + " to "
                        + result.getString(2) + ", SELECT 1 = " + result.getInt(3));
            }
            boolean denied = false;
            try {
                execute(connection, "CREATE TABLE public.xihe_app_ddl_probe (id integer)");
            } catch (SQLException expected) {
                denied = "42501".equals(expected.getSQLState());
                if (!denied) {
                    throw expected;
                }
            }
            if (!denied) {
                throw new SQLException("step=app-ddl: cp app unexpectedly created a table");
            }
            System.out.println("verify: cp app DDL denied");
        }
    }

    private static void ensureRole(Connection connection, String role, String password) throws SQLException {
        if (scalar(connection, "SELECT 1 FROM pg_roles WHERE rolname = ?", role) == null) {
            execute(connection, "CREATE ROLE " + quoteIdentifier(role) + " LOGIN PASSWORD "
                    + quoteLiteral(password) + " NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
            System.out.println("role: " + role + " created");
            return;
        }
        execute(connection, "ALTER ROLE " + quoteIdentifier(role) + " WITH LOGIN PASSWORD "
                + quoteLiteral(password) + " NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
        System.out.println("role: " + role + " verified");
    }

    private static void requireRole(Connection connection, String role) throws SQLException {
        requireScalar(connection, "role", "SELECT 1 FROM pg_roles WHERE rolname = ?", role);
        String superuser = scalar(connection,
                "SELECT CASE WHEN rolsuper THEN 't' ELSE 'f' END FROM pg_roles WHERE rolname = ?", role);
        String bypass = scalar(connection,
                "SELECT CASE WHEN rolbypassrls THEN 't' ELSE 'f' END FROM pg_roles WHERE rolname = ?", role);
        if (!"f".equals(superuser) || !"f".equals(bypass)) {
            throw new SQLException("step=role: " + role + " must be NOSUPERUSER NOBYPASSRLS");
        }
    }

    private static void requireExtension(Connection connection, String extension) throws SQLException {
        String version = scalar(connection,
                "SELECT extversion FROM pg_extension WHERE extname = ?", extension);
        if (version == null) {
            throw new SQLException("step=extension: pg_extension has no row for " + extension);
        }
        System.out.println("extension: " + extension + " " + version + " verified");
    }

    /** One nullable column of the first row (NULL when there is no row). */
    private static String scalar(Connection connection, String sql, String parameter) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static void requireScalar(Connection connection, String step, String sql, String parameter)
            throws SQLException {
        if (scalar(connection, sql, parameter) == null) {
            throw new SQLException("step=" + step + ": verification query returned no row for " + parameter);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String quoteIdentifier(String identifier) {
        if (!identifier.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            fail(2, "identifier is not a plain name: " + identifier);
        }
        return "\"" + identifier + "\"";
    }

    private static String quoteLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String require(String value, String flag) {
        if (value == null || value.isBlank()) {
            fail(2, flag + " needs a value");
        }
        return value;
    }

    private static String envOr(String current, String name) {
        if (!current.isBlank()) {
            return current;
        }
        String value = System.getenv(name);
        return value == null ? "" : value;
    }

    private static void requireSecret(String value, String name) {
        if (value == null || value.isBlank()) {
            fail(2, "missing " + name);
        }
    }

    private static void fail(int code, String message) {
        System.err.println("bootstrap: " + message.toLowerCase(Locale.ROOT));
        System.exit(code);
    }
}
