package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public class ReusableTestDatabaseRouting implements DataSource {
    static final String DEFAULT_KEY = "reuse-default";
    public static final String SEED_DATABASE = "xihe_t_reuse_seed";
    private static final Object SEED_LOCK = new Object();
    private static volatile String seedSnapshotDatabase;
    private static volatile String seedSnapshotSource;
    private final Map<String, HikariDataSource> targets = new ConcurrentHashMap<>();
    private volatile HikariDataSource defaultTarget;
    private volatile String defaultDatabaseName;
    private volatile boolean seedVerifiedForThisContext;
    DataSource currentTarget() {
        String key = ReusableContextSupport.resolveKey();
        return target(key == null ? DEFAULT_KEY : key);
    }
    private synchronized HikariDataSource target(String key) {
        if (DEFAULT_KEY.equals(key) && defaultTarget != null) {
            return defaultTarget;
        }
        HikariDataSource existing = targets.get(key);
        if (existing != null) {
            return existing;
        }
        HikariDataSource created = create(key);
        targets.put(key, created);
        if (DEFAULT_KEY.equals(key)) {
            defaultTarget = created;
        }
        return created;
    }
    public void prepareSeedSnapshot() {
        if (seedVerifiedForThisContext) {
            return;
        }
        synchronized (SEED_LOCK) {
            String existing = seedSnapshotDatabase;
            if (existing == null) {
                String source = defaultDatabaseName;
                if (source == null) {
                    throw new IllegalStateException(
                            "default test database not initialised: context startup has not completed yet");
                }
                TestDatabaseProvider.snapshotOf(source, SEED_DATABASE);
                TestDatabaseProvider.verifySeedSnapshotContent(SEED_DATABASE);
                TestDatabaseProvider.useSnapshotSource(SEED_DATABASE);
                seedSnapshotDatabase = SEED_DATABASE;
                seedSnapshotSource = source;
                System.out.println("[test-db] reuse seed snapshot=" + SEED_DATABASE + " from=" + source
                        + " (startup seeds included, created once per JVM)");
            } else {
                TestDatabaseProvider.verifySeedSnapshotContent(existing);
                TestDatabaseProvider.useSnapshotSource(existing);
                System.out.println("[test-db] reuse seed snapshot=" + existing + " from="
                        + seedSnapshotSource + " (reused, not re-created — JVM-level gate)");
            }
            seedVerifiedForThisContext = true;
        }
    }
    private HikariDataSource create(String key) {
        TestDatabaseProvider.DatabaseRef database;
        if (DEFAULT_KEY.equals(key)) {
            database = TestDatabaseProvider.migratedDatabase(safeLabel(key));
            defaultDatabaseName = database.databaseName();
        } else {
            prepareSeedSnapshot();
            database = TestDatabaseProvider.migratedDatabase(safeLabel(key));
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(database.jdbcUrl());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(2);
        config.setPoolName("xh-reuse-" + safeLabel(key));
        return new HikariDataSource(config);
    }
    static String safeLabel(String key) {
        String normalized = key.replaceAll("[^a-z0-9]", "").toLowerCase();
        if (normalized.isEmpty()) {
            normalized = "default";
        }
        return "reuse" + normalized.substring(0, Math.min(10, normalized.length()));
    }
    @Override
    public Connection getConnection() throws SQLException {
        return currentTarget().getConnection();
    }
    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return currentTarget().getConnection(username, password);
    }
    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return currentTarget().getLogWriter();
    }
    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        currentTarget().setLogWriter(out);
    }
    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        currentTarget().setLoginTimeout(seconds);
    }
    @Override
    public int getLoginTimeout() throws SQLException {
        return currentTarget().getLoginTimeout();
    }
    @Override
    public Logger getParentLogger() {
        return Logger.getLogger("com.cc01cc.p.xihe.cp.support");
    }
    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isAssignableFrom(getClass())) {
            return iface.cast(this);
        }
        return currentTarget().unwrap(iface);
    }
    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isAssignableFrom(getClass()) || currentTarget().isWrapperFor(iface);
    }
    public synchronized void closeTarget(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        HikariDataSource removed = targets.remove(key);
        if (removed != null) {
            removed.close();
        }
    }
    public synchronized void closeTargets() {
        targets.values().forEach(HikariDataSource::close);
        targets.clear();
        defaultTarget = null;
    }
}
