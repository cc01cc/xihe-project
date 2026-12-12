package com.cc01cc.p.xihe.cp.policy.entity;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;

@Component
public class PermissionSetStore {
    private static final Logger log = LoggerFactory.getLogger(PermissionSetStore.class);
    public static final String REF_KEY = "$permSet";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile PermissionSetStore instance;
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private volatile Boolean available;
    public PermissionSetStore(JdbcTemplate jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }
    @PostConstruct
    void install() {
        instance = this;
    }
    public static PermissionSetStore current() {
        return instance;
    }
    public boolean isEnabled() {
        return ensureAvailable();
    }
    private boolean ensureAvailable() {
        Boolean cached = available;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (available == null) {
                available = probe();
            }
            return available;
        }
    }
    private boolean probe() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1 FROM permission_sets WHERE 1 = 0");
            return true;
        } catch (Exception e) {
            log.info("[POLICY] event=permission_set_store_absent reason={} — dedup off, snapshots keep"
                    + " the plain atom array (behaviour unchanged)", e.getMessage());
            return false;
        }
    }
    static String canonicalJson(JsonNode atoms) {
        if (atoms == null || atoms.isNull()) {
            return "[]";
        }
        if (!atoms.isArray()) {
            return null;
        }
        TreeSet<String> keys = new TreeSet<>();
        for (JsonNode atom : atoms) {
            String key = canonicalAtom(atom);
            if (key == null) {
                return null;
            }
            keys.add(key);
        }
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String key : keys) {
            if (!first) {
                sb.append(',');
            }
            sb.append(key);
            first = false;
        }
        return sb.append(']').toString();
    }
    private static String canonicalAtom(JsonNode atom) {
        if (atom == null || !atom.isObject()) {
            return null;
        }
        JsonNode actionClass = atom.get("actionClass");
        if (actionClass == null || !actionClass.isTextual()) {
            return null;
        }
        JsonNode resource = atom.get("resource");
        if (resource != null && !resource.isTextual()) {
            return null;
        }
        Iterator<String> names = atom.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            if (!"actionClass".equals(name) && !"resource".equals(name)) {
                return null;
            }
        }
        ObjectNode ordered = MAPPER.createObjectNode();
        ordered.put("actionClass", actionClass.asText());
        if (resource != null) {
            ordered.put("resource", resource.asText());
        }
        return ordered.toString();
    }
    public static String hashOf(String canonicalJson) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonicalJson.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
    public JsonNode store(JsonNode atoms) {
        if (atoms == null || atoms.isNull() || !ensureAvailable()) {
            return atoms;
        }
        if (atoms.isObject() && atoms.has(REF_KEY)) {
            return atoms;
        }
        String canonical = canonicalJson(atoms);
        if (canonical == null) {
            return atoms;
        }
        String hash = hashOf(canonical);
        try {
            jdbc.update(
                    "INSERT INTO permission_sets (hash, atoms) VALUES (?, ?::jsonb)"
                            + " ON CONFLICT (hash) DO NOTHING",
                    hash, canonical);
        } catch (RuntimeException e) {
            disable(e);
            return atoms;
        }
        ObjectNode ref = MAPPER.createObjectNode();
        ref.put(REF_KEY, hash);
        return ref;
    }
    public JsonNode resolve(JsonNode stored) {
        if (stored == null || stored.isNull() || !ensureAvailable()) {
            return stored;
        }
        if (!stored.isObject() || !stored.has(REF_KEY)) {
            return stored;
        }
        String hash = stored.path(REF_KEY).asText("");
        if (hash.isEmpty()) {
            return null;
        }
        try {
            List<String> rows = jdbc.query(
                    "SELECT atoms::text FROM permission_sets WHERE hash = ?",
                    (rs, index) -> rs.getString(1), hash);
            if (rows.isEmpty()) {
                log.warn("[POLICY] event=permission_set_missing hash={} (reference without a row)", hash);
                return null;
            }
            return MAPPER.readTree(rows.get(0));
        } catch (Exception e) {
            disable(e);
            return null;
        }
    }
    public Integer rowCount() {
        if (!ensureAvailable()) {
            return null;
        }
        try {
            return jdbc.queryForObject("SELECT count(*) FROM permission_sets", Integer.class);
        } catch (RuntimeException e) {
            disable(e);
            return null;
        }
    }
    public Integer referencedBy(String hash) {
        if (!ensureAvailable()) {
            return null;
        }
        try {
            Integer bindings = jdbc.queryForObject(
                    "SELECT count(*) FROM workspace_agents WHERE permissions_snapshot->>'" + REF_KEY + "' = ?",
                    Integer.class, hash);
            return bindings == null ? 0 : bindings;
        } catch (RuntimeException e) {
            disable(e);
            return null;
        }
    }
    private void disable(Exception e) {
        if (Boolean.TRUE.equals(available)) {
            available = false;
            log.warn("[POLICY] event=permission_set_store_disabled reason={} — snapshots fall back to"
                    + " the plain atom array (dedup off, behaviour unchanged)", e.getMessage());
        }
    }
}
