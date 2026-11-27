package com.cc01cc.p.xihe.cp.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

/**
 * task-875: content-hash shared storage for the permission snapshots.
 *
 * <p>The three-level model is unchanged — every carrier (grants rows, the binding's
 * {@code permissions_snapshot}, each session's {@code agent_permissions_snapshot}) still freezes its
 * own point-in-time value and the evaluator still intersects all of them. Only the <b>bytes</b>
 * change: an identical canonical atom set is stored once in {@code permission_sets}, and the carrier
 * column holds {@code {"$permSet":"<sha256>"}} instead of a second copy.</p>
 *
 * <p>The hook lives in the entity accessors, not in the writers. Every reader and writer of the two
 * carrier columns reaches them through {@code getPermissionsSnapshot()} /
 * {@code getAgentPermissionsSnapshot()} (verified: {@code GrantAuthorizationService:109/111},
 * {@code SessionReadService:63}, {@code WorkspaceAgentController:413}); there is no JPQL or native
 * projection of the raw column. One place therefore owns "what shape is this column in".</p>
 *
 * <p><b>Fail-open to the legacy shape, never silently.</b> The table only exists under Flyway; the H2
 * lane disables Flyway and has no such table. Availability is therefore probed once on a dedicated
 * connection — <i>not</i> through the shared {@link JdbcTemplate}, because a failing statement inside
 * an ambient transaction poisons it and would turn an optimisation into a test-wide rollback. When the
 * probe fails the store stays off, one line is logged, and every caller keeps storing the plain atom
 * array exactly as before.</p>
 */
@Component
public class PermissionSetStore {

    private static final Logger log = LoggerFactory.getLogger(PermissionSetStore.class);

    /** Key used inside a carrier column to mark "this is a reference, resolve it". */
    public static final String REF_KEY = "$permSet";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Static handle so JPA entities (no Spring wiring) reach the single store instance. */
    private static volatile PermissionSetStore instance;

    private final JdbcTemplate jdbc;
    private final DataSource dataSource;

    /** {@code null} = not probed yet; the probe runs at most once per store instance. */
    private volatile Boolean available;

    public PermissionSetStore(JdbcTemplate jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    @PostConstruct
    void install() {
        instance = this;
    }

    /** The store currently reachable from entities (null before startup). */
    public static PermissionSetStore current() {
        return instance;
    }

    /** True when dedup is actually in effect for this datasource. */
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

    /**
     * Dedicated-connection existence probe. Deliberately not {@code jdbc.execute}: on the H2 lane the
     * table is absent, and a failed statement there would mark the caller's transaction rollback-only.
     */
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

    /**
     * Canonical form: atoms sorted by their canonical text and de-duplicated.
     *
     * <p>Canonicalisation makes the hash a <i>content</i> hash — two callers building the same set in a
     * different order must share one row, otherwise the table would store one row per ordering. It is
     * semantics-preserving because the evaluator parses into a {@code Set} and rejects every field
     * except {@code actionClass}/{@code resource} ({@code GrantIntersectionEvaluator.parse}).</p>
     *
     * @return canonical JSON, or {@code null} when the node is not a well-formed atom array — then the
     *     caller stores the original value untouched and the evaluator keeps failing exactly as it does
     *     today, instead of this class silently repairing invalid input.
     */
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
        Iterator<String> names = atom.fieldNames();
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

    /**
     * Store {@code atoms} and return the value that belongs in the carrier column: a reference when
     * dedup is active, otherwise the original node untouched.
     */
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

    /**
     * Resolve a carrier column value back to its atom array.
     *
     * <p>A legacy value (plain array) is returned as-is, so pre-V192 rows keep working with no
     * backfill (D-215). A reference whose hash has no row returns {@code null}: the evaluator already
     * treats an absent snapshot as "this level confers nothing" (fail-closed), and inventing atoms
     * here would be strictly worse than denying.</p>
     */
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

    /** Row count, for the dedup reading ("N carriers, 1 stored set"). */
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

    /** Number of carriers whose column currently references {@code hash} (dedup evidence). */
    public Integer referencedBy(String hash) {
        if (!ensureAvailable()) {
            return null;
        }
        try {
            Integer bindings = jdbc.queryForObject(
                    "SELECT count(*) FROM workspace_agents WHERE permissions_snapshot->>'" + REF_KEY + "' = ?",
                    Integer.class, hash);
            Integer sessions = jdbc.queryForObject(
                    "SELECT count(*) FROM sessions WHERE agent_permissions_snapshot->>'" + REF_KEY + "' = ?",
                    Integer.class, hash);
            return (bindings == null ? 0 : bindings) + (sessions == null ? 0 : sessions);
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
