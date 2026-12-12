package com.cc01cc.p.xihe.cp.integration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

public final class TestDatabaseProvider {
    private static final String IMAGE = "pgvector/pgvector:pg17";
    private static final String BOOT_DATABASE = "xihe_cp_boot";
    private static final String TEMPLATE_DATABASE = "xihe_cp_tpl";
    private static final String USERNAME = "test";
    private static final String PASSWORD = TestDataFactory.PASSWORD;
    private static final String DRIVER = "org.postgresql.Driver";
    private static final Logger LOG = LoggerFactory.getLogger(TestDatabaseProvider.class);
    private static final String STARTUP_TIMEOUT_ENV = "XIHE_TESTCONTAINER_STARTUP_TIMEOUT";
    private static final Object LOCK = new Object();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String JVM_ID = Long.toString(ProcessHandle.current().pid());
    private static PostgreSQLContainer container;
    private static boolean templateReady;
    private static final String SEED_SNAPSHOT_DATABASE = "xihe_t_reuse_seed";
    private static volatile String snapshotSource;
    private static volatile boolean templateOnlyIsolation;
    private TestDatabaseProvider() {
    }
    public record DatabaseRef(String databaseName, String jdbcUrl, String username, String password) {
    }
    public static DatabaseRef migratedDatabase(String label) {
        return allocate(label, true);
    }
    public static DatabaseRef templateClone(String label) {
        ensureStarted();
        ensureTemplate();
        String databaseName = databaseName(label);
        createDatabase(databaseName, TEMPLATE_DATABASE, false, label);
        lastDatabaseName = databaseName;
        return new DatabaseRef(databaseName, jdbcUrl(databaseName), USERNAME, PASSWORD);
    }
    public static DatabaseRef emptyDatabase(String label) {
        return allocate(label, false);
    }
    public static String lastDatabaseName() {
        return lastDatabaseName;
    }
    private static volatile String lastDatabaseName = "(none)";
    private static DatabaseRef allocate(String label, boolean fromTemplate) {
        ensureStarted();
        if (fromTemplate) {
            ensureTemplate();
        }
        String databaseName = databaseName(label);
        String templateDatabase = fromTemplate && !templateOnlyIsolation && snapshotSource != null
                ? snapshotSource
                : (fromTemplate ? TEMPLATE_DATABASE : null);
        createDatabase(databaseName, templateDatabase, false, label);
        lastDatabaseName = databaseName;
        return new DatabaseRef(databaseName, jdbcUrl(databaseName), USERNAME, PASSWORD);
    }
    private static void ensureStarted() {
        synchronized (LOCK) {
            if (container == null) {
                PostgreSQLContainer started = new PostgreSQLContainer(IMAGE)
                        .withDatabaseName(BOOT_DATABASE)
                        .withUsername(USERNAME)
                        .withPassword(PASSWORD)
                        .withLabels(TestContainerLabels.runId());
                long startupTimeoutSeconds = startupTimeoutSeconds();
                if (startupTimeoutSeconds > 0) {
                    started.withStartupTimeout(Duration.ofSeconds(startupTimeoutSeconds));
                    LOG.info("Testcontainers startup timeout = {} s (from {})",
                            startupTimeoutSeconds, STARTUP_TIMEOUT_ENV);
                }
                started.start();
                container = started;
            }
        }
    }
    private static long startupTimeoutSeconds() {
        String raw = System.getenv(STARTUP_TIMEOUT_ENV);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            if (seconds <= 0) {
                throw new IllegalStateException(STARTUP_TIMEOUT_ENV + " must be a positive integer (seconds), got: " + raw);
            }
            return seconds;
        } catch (NumberFormatException failure) {
            throw new IllegalStateException(STARTUP_TIMEOUT_ENV + " must be a positive integer (seconds), got: " + raw, failure);
        }
    }
    private static void ensureTemplate() {
        synchronized (LOCK) {
            if (templateReady) {
                return;
            }
            prepareTemplate();
            templateReady = true;
        }
    }
    private static void prepareTemplate() {
        try (Connection connection = connect(BOOT_DATABASE);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + TEMPLATE_DATABASE);
        } catch (SQLException failure) {
            throw new IllegalStateException("could not create template database " + TEMPLATE_DATABASE, failure);
        }
        Flyway.configure()
                .dataSource(jdbcUrl(TEMPLATE_DATABASE), USERNAME, PASSWORD)
                .locations("classpath:db/migration")
                .baselineOnMigrate(false)
                .load()
                .migrate();
        try (Connection connection = connect(BOOT_DATABASE);
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + TEMPLATE_DATABASE + "' AND pid <> pg_backend_pid()");
        } catch (SQLException failure) {
            throw new IllegalStateException("could not release template database sessions", failure);
        }
    }
    public static DatabaseRef snapshotOf(String sourceDatabaseName, String targetDatabaseName) {
        ensureStarted();
        createDatabase(targetDatabaseName, sourceDatabaseName, true, "snapshot");
        return new DatabaseRef(targetDatabaseName, jdbcUrl(targetDatabaseName), USERNAME, PASSWORD);
    }
    public static void useSnapshotSource(String databaseName) {
        snapshotSource = databaseName;
    }
    public static void beginTemplateOnlyIsolation() {
        templateOnlyIsolation = true;
    }
    public static void endTemplateOnlyIsolation() {
        templateOnlyIsolation = false;
    }
    private static void createDatabase(String targetName, String templateName,
                                       boolean terminateSource, String label) {
        long deadlineNanos = System.nanoTime() + 5_000_000_000L;
        SQLException lastFailure = null;
        int attempt = 0;
        while (true) {
            attempt++;
            try (Connection connection = connect(BOOT_DATABASE);
                 Statement statement = connection.createStatement()) {
                if (terminateSource && templateName != null) {
                    statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                            + " WHERE datname = '" + templateName + "' AND pid <> pg_backend_pid()");
                }
                statement.execute(templateName == null
                        ? "CREATE DATABASE " + targetName
                        : "CREATE DATABASE " + targetName + " TEMPLATE " + templateName);
                return;
            } catch (SQLException failure) {
                if (isDuplicateDatabase(failure)) {
                    throw new IllegalStateException("test database " + targetName
                            + " already exists (SQLState 42P04, label=" + label
                            + "); refusing to retry — a duplicate name is a permanent condition,"
                            + " not a TEMPLATE-session race", failure);
                }
                lastFailure = failure;
            }
            if (System.nanoTime() >= deadlineNanos) {
                throw new IllegalStateException("could not create test database " + targetName
                        + " in " + attempt + " attempts (label=" + label + ")", lastFailure);
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while creating test database " + targetName, lastFailure);
            }
        }
    }
    private static boolean isDuplicateDatabase(SQLException failure) {
        return "42P04".equals(failure.getSQLState());
    }
    public static void verifySeedSnapshotContent(String databaseName) {
        ensureStarted();
        ensureTemplate();
        long expected = maxAppliedMigration(TEMPLATE_DATABASE);
        long actual = maxAppliedMigration(databaseName);
        if (actual != expected) {
            throw new IllegalStateException("seed snapshot " + databaseName
                    + " is not at the template head: max applied migration " + actual
                    + " != template " + expected + " (empty or half-migrated database)");
        }
        int admins = scalar(databaseName, "select count(*) from users where email = 'admin@xihe.local'");
        int owners = scalar(databaseName, "select count(*) from instance_owner");
        if (admins != 1 || owners < 1) {
            throw new IllegalStateException("seed snapshot " + databaseName
                    + " lacks the startup seeds: admin@xihe.local rows=" + admins
                    + ", instance_owner rows=" + owners
                    + " (DataSeeder output missing — refusing to clone class databases from it)");
        }
    }
    private static long maxAppliedMigration(String databaseName) {
        String sql = "select coalesce(max(version::numeric), 0) from flyway_schema_history where success";
        try (Connection connection = connect(databaseName);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        } catch (SQLException failure) {
            if ("42P01".equals(failure.getSQLState())) {
                return 0L;
            }
            throw new IllegalStateException("could not read flyway history of " + databaseName, failure);
        }
    }
    private static int scalar(String databaseName, String sql) {
        try (Connection connection = connect(databaseName);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        } catch (SQLException failure) {
            throw new IllegalStateException("could not run [" + sql + "] on " + databaseName, failure);
        }
    }
    private static String databaseName(String label) {
        return databaseNameFor(label, JVM_ID, SEQUENCE.incrementAndGet());
    }
    static String databaseNameFor(String label, String jvmId, int sequence) {
        String slug = (label == null ? "db" : label).toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (slug.isEmpty()) {
            slug = "db";
        }
        String suffix = "_p" + jvmId + "_" + String.format("%03d", sequence);
        int maxSlug = 63 - "xihe_t_".length() - suffix.length();
        if (maxSlug < 1) {
            throw new IllegalStateException("cannot fit a Postgres identifier for jvmId=" + jvmId);
        }
        if (slug.length() > maxSlug) {
            slug = slug.substring(0, maxSlug);
        }
        return "xihe_t_" + slug + suffix;
    }
    private static String jdbcUrl(String databaseName) {
        return String.format("jdbc:postgresql://%s:%d/%s",
                container.getHost(), container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), databaseName);
    }
    private static Connection connect(String databaseName) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(databaseName), USERNAME, PASSWORD);
    }
    public static String driverClassName() {
        return DRIVER;
    }
}
