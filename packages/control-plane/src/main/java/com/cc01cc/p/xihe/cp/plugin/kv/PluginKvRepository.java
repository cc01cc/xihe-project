package com.cc01cc.p.xihe.cp.plugin.kv;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PluginKvRepository {
    private static final String COLUMNS = "key, value::text AS value_text, version, expires_at";
    private static final String LIVE = " AND (expires_at IS NULL OR expires_at > now())";
    private static final RowMapper<PluginKvRow> ROW_MAPPER = (rs, rowNum) -> {
        OffsetDateTime expiresAt = rs.getObject("expires_at", OffsetDateTime.class);
        return new PluginKvRow(
                rs.getString("key"),
                rs.getString("value_text"),
                rs.getLong("version"),
                expiresAt == null ? null : expiresAt.toInstant());
    };
    private final JdbcTemplate jdbc;
    public PluginKvRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public Optional<PluginKvRow> find(UUID bindingId, String namespace, String key) {
        List<PluginKvRow> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM plugin_kv WHERE binding_id = ? AND namespace = ? AND key = ?" + LIVE,
                ROW_MAPPER, bindingId, namespace, key);
        return rows.stream().findFirst();
    }
    public boolean insert(UUID bindingId, String namespace, String key, String valueJson, Instant expiresAt) {
        int rows = jdbc.update("INSERT INTO plugin_kv "
                        + "(binding_id, namespace, key, value, version, expires_at, updated_at) "
                        + "VALUES (?, ?, ?, ?::jsonb, 1, ?, now()) "
                        + "ON CONFLICT (binding_id, namespace, key) DO NOTHING",
                bindingId, namespace, key, valueJson, timestamp(expiresAt));
        return rows == 1;
    }
    public int updateWithVersion(UUID bindingId, String namespace, String key, long expectedVersion,
                                 String valueJson, Instant expiresAt) {
        return jdbc.update("UPDATE plugin_kv SET value = ?::jsonb, version = version + 1, expires_at = ?, "
                        + "updated_at = now(), orphaned_at = NULL "
                        + "WHERE binding_id = ? AND namespace = ? AND key = ? AND version = ?",
                valueJson, timestamp(expiresAt), bindingId, namespace, key, expectedVersion);
    }
    public int updateAnyVersion(UUID bindingId, String namespace, String key,
                               String valueJson, Instant expiresAt) {
        return jdbc.update("UPDATE plugin_kv SET value = ?::jsonb, version = version + 1, expires_at = ?, "
                        + "updated_at = now(), orphaned_at = NULL "
                        + "WHERE binding_id = ? AND namespace = ? AND key = ?",
                valueJson, timestamp(expiresAt), bindingId, namespace, key);
    }
    public int delete(UUID bindingId, String namespace, String key) {
        return jdbc.update("DELETE FROM plugin_kv WHERE binding_id = ? AND namespace = ? AND key = ?",
                bindingId, namespace, key);
    }
    public int deleteWithVersion(UUID bindingId, String namespace, String key, long expectedVersion) {
        return jdbc.update("DELETE FROM plugin_kv "
                        + "WHERE binding_id = ? AND namespace = ? AND key = ? AND version = ?",
                bindingId, namespace, key, expectedVersion);
    }
    public long countLiveKeys(UUID bindingId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM plugin_kv WHERE binding_id = ?" + LIVE,
                Long.class, bindingId);
        return count == null ? 0L : count;
    }
    public List<PluginKvRow> list(UUID bindingId, String namespace, String likePattern,
                                  String afterKey, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS
                + " FROM plugin_kv WHERE binding_id = ? AND namespace = ?" + LIVE);
        List<Object> args = new ArrayList<>();
        args.add(bindingId);
        args.add(namespace);
        if (likePattern != null) {
            sql.append(" AND key LIKE ?");
            args.add(likePattern);
        }
        if (afterKey != null) {
            sql.append(" AND key > ?");
            args.add(afterKey);
        }
        sql.append(" ORDER BY key ASC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), ROW_MAPPER, args.toArray());
    }
    public int deleteOrphanedBefore(Instant cutoff, int limit) {
        return jdbc.update(
                "DELETE FROM plugin_kv k WHERE k.ctid IN ("
                        + " SELECT o.ctid FROM plugin_kv o"
                        + " WHERE NOT EXISTS (SELECT 1 FROM plugin_bindings b"
                        + " WHERE b.id = o.binding_id)"
                        + " AND COALESCE(o.orphaned_at, o.updated_at) < ?"
                        + " LIMIT ?)",
                timestamp(cutoff), limit);
    }
    private static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
