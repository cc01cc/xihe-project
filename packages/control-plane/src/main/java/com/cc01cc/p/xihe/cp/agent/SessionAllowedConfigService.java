package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.Constraint;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * DEV-017 §5 / task-1522: the sub-agent's frozen configuration boundary.
 *
 * <p>At spawn the child gets one {@code session_allowed_config} row per key, inside the same
 * transaction that creates the child Session. The row holds the narrowed constraint:
 * {@code declared constraint ∧ parent allowed}, with per-key min/max, enum and allowlist
 * intersected and budget ceilings reduced to what the parent has left. Nothing is re-resolved
 * later: a parent edit after spawn cannot rewrite the child's rows.</p>
 *
 * <p>The key set is not "whatever the parent had". It is exactly the declared keys whose
 * {@code layers} include a layer a session may write (anything except {@code instance}). A row
 * for a key outside that set, or a missing row inside it, is a write error and refuses the
 * spawn rather than leaving a silently incomplete boundary.</p>
 *
 * <p>Only the configuration boundary lives here. Permissions are not copied into this table
 * (DEV-017 §5.3); the child keeps the existing fail-closed binding gate and its own per-run
 * permission snapshot.</p>
 */
@Service
public class SessionAllowedConfigService {

    private static final Logger logger = LoggerFactory.getLogger(SessionAllowedConfigService.class);
    private static final String TABLE = "session_allowed_config";
    private static final String BUDGET_KEY = "agent-config.runMaxTokens";

    private final ConfigKeyRegistry registry;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public SessionAllowedConfigService(ConfigKeyRegistry registry, JdbcTemplate jdbc,
                                      ObjectMapper objectMapper) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /** One frozen boundary row, as stored and as read back. */
    public record AllowedRow(String key, ObjectNode constraint, String sourceLayer) {}

    /**
     * Computes and writes the child's rows. Must run inside the spawn transaction, after the
     * child Session row exists (the FK is {@code ON DELETE CASCADE} on {@code sessions}).
     *
     * <p>Input is the parent Session (for a spawn parent its own rows) plus the parent's frozen
     * snapshot (root value provenance) and the parent Run (remaining budget). No upper layer is
     * re-read, so the result is reproducible from the parent's frozen state alone.</p>
     *
     * @return the rows written, in key order
     */
    public List<AllowedRow> freezeForChild(UUID childSessionId, Session parentSession,
                                           ChatRun parentRun, JsonNode parentSnapshot) {
        List<AllowedRow> parentRows = parentSession.getKind() != null
                && Session.KIND_SPAWN.equals(parentSession.getKind())
                ? rowsFor(parentSession.getId())
                : List.of();
        Map<String, AllowedRow> parentByKey = new java.util.LinkedHashMap<>();
        parentRows.forEach(row -> parentByKey.put(row.key(), row));

        Instant snapshotAt = Instant.now();
        List<AllowedRow> computed = new ArrayList<>();
        for (String key : expectedChildWritableKeys()) {
            KeyDecl declaration = registry.all().stream()
                    .filter(row -> row.key().equals(key))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "declared key vanished while computing the child boundary: " + key));
            AllowedRow parentRow = parentByKey.get(key);
            ObjectNode constraint = merge(declaration, parentRow);
            applyRemainingBudget(constraint, key, parentSnapshot, parentRun);
            String sourceLayer = sourceLayer(declaration, parentRow, parentSnapshot);
            computed.add(new AllowedRow(key, constraint, sourceLayer));
        }
        assertExactKeySet(computed);

        jdbc.batchUpdate("INSERT INTO " + TABLE
                        + " (session_id, key, constraint_json, source_layer, snapshot_at)"
                        + " VALUES (?, ?, ?::jsonb, ?, ?)",
                computed.stream().map(row -> new Object[] {
                        childSessionId, row.key(), row.constraint().toString(),
                        row.sourceLayer(), java.sql.Timestamp.from(snapshotAt)}).toList());
        logger.info("[LIFECYCLE] service=cp event=session_allowed_config_frozen childSessionId={}"
                + " parentSessionId={} keys={}", childSessionId, parentSession.getId(), computed.size());
        return computed;
    }

    /** Reads back one session's frozen boundary; empty for a root session (no narrowing applies). */
    public List<AllowedRow> rowsFor(UUID sessionId) {
        return jdbc.query("SELECT key, constraint_json::text, source_layer FROM " + TABLE
                        + " WHERE session_id = ? ORDER BY key",
                (rs, index) -> new AllowedRow(rs.getString(1),
                        readObject(rs.getString(2)), rs.getString(3)),
                sessionId);
    }

    /**
     * The exact key set a child session must carry: every declared key with at least one
     * non-{@code instance} layer. Instance-only keys are nobody's to change inside a session,
     * so they are not part of the boundary.
     */
    public Set<String> expectedChildWritableKeys() {
        Set<String> keys = new TreeSet<>();
        for (KeyDecl row : registry.all()) {
            if (row.layers().stream().anyMatch(layer -> !"instance".equals(layer))) {
                keys.add(row.key());
            }
        }
        return keys;
    }

    /**
     * Validates one configuration change against the child's frozen rows. A child that carries no
     * rows at all fails closed: "no rows" is not "no restriction", it is a missing V211 boundary
     * and must never fall back to the declaration-only path. A child outside its boundary is
     * refused with the key, the source layer and the stored {@code constraint_json}, so the
     * refusal is attributable rather than a bare 400.
     */
    public void requireWithinAllowed(UUID sessionId, Map<String, String> changes) {
        List<AllowedRow> rows = rowsFor(sessionId);
        if (rows.isEmpty()) {
            throw outsideAllowed("-", "-", "-",
                    "child session has no frozen allowed-config boundary; refusing the write");
        }
        Map<String, AllowedRow> byKey = new java.util.LinkedHashMap<>();
        rows.forEach(row -> byKey.put(row.key(), row));
        for (Map.Entry<String, String> change : changes.entrySet()) {
            String key = change.getKey();
            AllowedRow row = byKey.get(key);
            if (row == null) {
                AllowedRow topLevel = byKey.get(topLevelOf(key));
                if (topLevel == null) {
                    throw outsideAllowed(key, "-", "-",
                            "key is not part of this session's allowed configuration");
                }
                row = topLevel;
            }
            if (!within(row.constraint(), change.getValue())) {
                throw outsideAllowed(key, row.sourceLayer(), row.constraint().toString(),
                        "value is outside the frozen boundary");
            }
        }
    }

    private void assertExactKeySet(List<AllowedRow> rows) {
        Set<String> expected = expectedChildWritableKeys();
        Set<String> actual = new LinkedHashSet<>();
        rows.forEach(row -> actual.add(row.key()));
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        Set<String> extra = new TreeSet<>(actual);
        extra.removeAll(expected);
        if (!missing.isEmpty() || !extra.isEmpty() || actual.size() != rows.size()) {
            throw new IllegalStateException("session_allowed_config key set must equal the declared"
                    + " child-writable keys; missing=" + missing + " extra=" + extra);
        }
    }

    private ObjectNode merge(KeyDecl declaration, AllowedRow parentRow) {
        Constraint declared = declaration.constraint();
        ObjectNode node = objectMapper.createObjectNode();
        if (declared.min() != null) {
            node.put("min", declared.min().stripTrailingZeros().toPlainString());
        }
        if (declared.max() != null) {
            node.put("max", declared.max().stripTrailingZeros().toPlainString());
        }
        if (declared.enumValues() != null && !declared.enumValues().isEmpty()) {
            node.set("enum", array(declared.enumValues()));
        }
        if (declared.allowlist() != null && !declared.allowlist().isEmpty()) {
            node.set("allowlist", array(declared.allowlist()));
        }
        if (declared.pattern() != null) {
            node.put("pattern", declared.pattern());
        }
        if (declared.locked() != null) {
            node.put("locked", declared.locked());
        }
        if (declared.mode() != null) {
            node.put("mode", declared.mode());
        }
        if (parentRow == null) {
            return node;
        }
        // min tightens upward, max tightens downward; enum/allowlist intersect.
        BigDecimal parentMin = decimal(parentRow.constraint().get("min"));
        BigDecimal declaredMin = declared.min();
        if (parentMin != null && (declaredMin == null || parentMin.compareTo(declaredMin) > 0)) {
            node.put("min", parentMin.stripTrailingZeros().toPlainString());
        }
        BigDecimal parentMax = decimal(parentRow.constraint().get("max"));
        BigDecimal declaredMax = declared.max();
        if (parentMax != null && (declaredMax == null || parentMax.compareTo(declaredMax) < 0)) {
            node.put("max", parentMax.stripTrailingZeros().toPlainString());
        }
        intersect(node, "enum", parentRow.constraint().get("enum"));
        intersect(node, "allowlist", parentRow.constraint().get("allowlist"));
        return node;
    }

    private void applyRemainingBudget(ObjectNode constraint, String key, JsonNode parentSnapshot,
                                      ChatRun parentRun) {
        if (!BUDGET_KEY.equals(key) || parentSnapshot == null || parentRun == null
                || parentRun.getBudgetConsumed() == null) {
            return;
        }
        String parentBudget = parentSnapshot.path("values").path(BUDGET_KEY).path("v").asText("");
        if (parentBudget.isBlank()) {
            return;
        }
        BigDecimal remaining;
        try {
            remaining = new BigDecimal(parentBudget.trim())
                    .subtract(BigDecimal.valueOf(parentRun.getBudgetConsumed()));
        } catch (NumberFormatException malformed) {
            return;
        }
        if (remaining.signum() < 0) {
            remaining = BigDecimal.ZERO;
        }
        BigDecimal currentMax = decimal(constraint.get("max"));
        if (currentMax == null || remaining.compareTo(currentMax) < 0) {
            constraint.put("max", remaining.stripTrailingZeros().toPlainString());
        }
    }

    private String sourceLayer(KeyDecl declaration, AllowedRow parentRow, JsonNode parentSnapshot) {
        if (parentRow != null) {
            return parentRow.sourceLayer();
        }
        String topLevel = declaration.domain() + "." + declaration.topLevelKey();
        String source = parentSnapshot == null ? "" : parentSnapshot.path("values")
                .path(topLevel).path("src").asText("");
        return source.isBlank() ? "instance" : source;
    }

    private boolean within(ObjectNode constraint, String raw) {
        String value = raw == null ? "" : raw;
        BigDecimal numeric = decimal(constraint.get("min") != null || constraint.get("max") != null
                ? textNode(value) : null);
        BigDecimal min = decimal(constraint.get("min"));
        BigDecimal max = decimal(constraint.get("max"));
        if (min != null || max != null) {
            if (numeric == null) {
                return false;
            }
            if (min != null && numeric.compareTo(min) < 0) {
                return false;
            }
            if (max != null && numeric.compareTo(max) > 0) {
                return false;
            }
        }
        JsonNode enumNode = constraint.get("enum");
        if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
            if (!containsText(enumNode, value)) {
                return false;
            }
        }
        JsonNode allowlist = constraint.get("allowlist");
        if (allowlist != null && allowlist.isArray() && !allowlist.isEmpty()) {
            for (String item : arrayItems(value)) {
                if (!containsText(allowlist, item)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<String> arrayItems(String raw) {
        List<String> items = new ArrayList<>();
        String trimmed = raw.trim();
        if (!trimmed.startsWith("[")) {
            items.add(trimmed);
            return items;
        }
        JsonNode node;
        try {
            node = new ObjectMapper().readTree(trimmed);
        } catch (Exception malformed) {
            items.add(trimmed);
            return items;
        }
        if (node.isArray()) {
            node.forEach(item -> items.add(item.asText()));
        }
        return items;
    }

    private static boolean containsText(JsonNode array, String value) {
        for (JsonNode item : array) {
            if (item.asText().equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return new BigDecimal(node.asText().trim());
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    private static JsonNode textNode(String value) {
        return new com.fasterxml.jackson.databind.node.TextNode(value);
    }

    private void intersect(ObjectNode target, String field, JsonNode parentValues) {
        JsonNode declared = target.get(field);
        if (parentValues == null || !parentValues.isArray() || parentValues.isEmpty()) {
            return;
        }
        if (declared == null || !declared.isArray() || declared.isEmpty()) {
            target.set(field, parentValues.deepCopy());
            return;
        }
        ArrayNode intersection = objectMapper.createArrayNode();
        for (JsonNode parent : parentValues) {
            if (containsText(declared, parent.asText())) {
                intersection.add(parent.asText());
            }
        }
        target.set(field, intersection);
    }

    private ArrayNode array(List<String> values) {
        ArrayNode node = objectMapper.createArrayNode();
        values.forEach(node::add);
        return node;
    }

    private ObjectNode readObject(String text) {
        try {
            JsonNode node = objectMapper.readTree(text);
            return node instanceof ObjectNode object ? object : objectMapper.createObjectNode();
        } catch (Exception malformed) {
            throw new IllegalStateException("session_allowed_config.constraint_json is not JSON", malformed);
        }
    }

    private String topLevelOf(String key) {
        int dot = key.indexOf('.');
        if (dot < 0) {
            return key;
        }
        String domain = key.substring(0, dot);
        List<KeyDecl> rows = registry.rows(domain);
        String best = key;
        for (KeyDecl row : rows) {
            String candidate = domain + "." + row.topLevelKey();
            if (candidate.length() < best.length() && key.startsWith(candidate + ".")) {
                best = candidate;
            }
        }
        return best;
    }

    private static CpApiException outsideAllowed(String key, String sourceLayer,
                                                 String constraintJson, String reason) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_OUTSIDE_ALLOWED",
                key + " " + reason + "; source_layer=" + sourceLayer
                        + ", constraint_json=" + constraintJson);
    }
}
