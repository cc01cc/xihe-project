package com.cc01cc.p.xihe.cp.plugin.records;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PluginRecordsRepository {
    private static final String COLUMNS = "id, doc::text AS doc_json, version, updated_at";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final PluginRecordsLimits limits;
    public PluginRecordsRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            PluginRecordsLimits limits) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.limits = limits;
    }
    public record Row(String id, String docJson, long version, Instant updatedAt, String sortKey) {
    }
    public Optional<Row> find(UUID bindingId, String collection, String id) {
        List<Row> rows = timed(() -> jdbc.query(
                "SELECT " + COLUMNS + " FROM plugin_records WHERE binding_id = ?"
                        + " AND collection = ? AND id = ?",
                (rs, index) -> row(rs, false), bindingId, collection, id));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }
    public List<Row> page(UUID bindingId, String collection, PluginQueryCompiler.Plan plan,
            int fetchLimit) {
        List<Object> args = new ArrayList<>();
        args.add(bindingId);
        args.add(collection);
        args.addAll(plan.whereArgs());
        args.add(fetchLimit);
        String sql = "SELECT " + COLUMNS + ", " + plan.sortKeySql() + " AS sort_key"
                + " FROM plugin_records WHERE binding_id = ?"
                + " AND collection = ? AND " + plan.whereSql() + " " + plan.orderSql() + " LIMIT ?";
        return timed(() -> jdbc.query(sql, (rs, index) -> row(rs, true), args.toArray()));
    }
    public long count(UUID bindingId, String collection) {
        Long count = timed(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM plugin_records WHERE binding_id = ? AND collection = ?",
                Long.class, bindingId, collection));
        return count == null ? 0L : count;
    }
    public Row upsert(UUID bindingId, String collection, String id, String docJson) {
        return timed(() -> jdbc.queryForObject(
                "INSERT INTO plugin_records (binding_id, collection, id, doc, version, updated_at)"
                        + " VALUES (?, ?, ?, CAST(? AS jsonb), 1, NOW())"
                        + " ON CONFLICT (binding_id, collection, id) DO UPDATE"
                        + " SET doc = EXCLUDED.doc, version = plugin_records.version + 1,"
                        + " updated_at = NOW()"
                        + " RETURNING " + COLUMNS,
                (rs, index) -> row(rs, false), bindingId, collection, id, docJson));
    }
    public Row insert(UUID bindingId, String collection, String id, String docJson) {
        return timed(() -> jdbc.queryForObject(
                "INSERT INTO plugin_records (binding_id, collection, id, doc, version, updated_at)"
                        + " VALUES (?, ?, ?, CAST(? AS jsonb), 1, NOW()) RETURNING " + COLUMNS,
                (rs, index) -> row(rs, false), bindingId, collection, id, docJson));
    }
    public boolean delete(UUID bindingId, String collection, String id) {
        Integer removed = timed(() -> jdbc.update(
                "DELETE FROM plugin_records WHERE binding_id = ? AND collection = ? AND id = ?",
                bindingId, collection, id));
        return removed != null && removed > 0;
    }
    String currentStatementTimeout() {
        return timed(() -> jdbc.queryForObject("SELECT current_setting('statement_timeout')",
                String.class));
    }
    public int deleteOrphanedBefore(Instant cutoff, int limit) {
        Integer deleted = timed(() -> jdbc.update(
                "DELETE FROM plugin_records r WHERE r.ctid IN ("
                        + " SELECT o.ctid FROM plugin_records o"
                        + " WHERE NOT EXISTS (SELECT 1 FROM plugin_bindings b"
                        + " WHERE b.id = o.binding_id)"
                        + " AND o.updated_at < ?"
                        + " LIMIT ?)",
                OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC), limit));
        return deleted == null ? 0 : deleted;
    }
    private <T> T timed(java.util.function.Supplier<T> body) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class,
                    Integer.toString(limits.statementTimeoutMs()));
            return body.get();
        });
    }
    private static Row row(java.sql.ResultSet rs, boolean withSortKey) throws java.sql.SQLException {
        Timestamp updatedAt = rs.getTimestamp("updated_at");
        return new Row(rs.getString("id"), rs.getString("doc_json"), rs.getLong("version"),
                updatedAt == null ? null
                        : OffsetDateTime.ofInstant(updatedAt.toInstant(), ZoneOffset.UTC).toInstant(),
                withSortKey ? rs.getString("sort_key") : null);
    }
}
