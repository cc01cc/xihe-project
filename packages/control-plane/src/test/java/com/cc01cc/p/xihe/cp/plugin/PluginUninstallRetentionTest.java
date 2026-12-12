package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = {
        "cp.plugin.enabled=true",
        "cp.plugin.advisory-lock=false",
        "cp.plugin.retention.batch-size=2",
        "cp.plugin.retention.max-batches=1"
})
class PluginUninstallRetentionTest extends AbstractIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path PACKAGE_ROOT = createPackageRoot();
    @DynamicPropertySource
    static void packageRoot(DynamicPropertyRegistry registry) {
        registry.add("cp.plugin.package-root", () -> PACKAGE_ROOT.toString());
    }
    @Autowired
    private PluginCatalogService catalog;
    @Autowired
    private PluginDataRetentionService retention;
    @Autowired
    private JdbcTemplate jdbc;
    @Test
    void uninstallKeepsDataThroughTheGracePeriod() {
        Fixture fixture = uninstalledPlugin();
        retention.scheduledPurge();
        assertEquals(1, count("plugin_kv", fixture.bindingId()));
        assertEquals(1, count("plugin_records", fixture.bindingId()));
        assertEquals(1, count("plugin_index_declarations", fixture.bindingId()));
        assertEquals(List.of("plugin.install", "plugin.disable", "plugin.uninstall"),
                lifecycleActions(fixture.pluginId()));
    }
    @Test
    void expiredOrphansAreReapedButAuditAndIndexRecordStay() {
        drainOrphans();
        Fixture fixture = uninstalledPlugin();
        ageData(fixture.bindingId(), Instant.now().minus(8, ChronoUnit.DAYS));
        int auditsBefore = countPurgeAudits();
        PluginDataRetentionService.PurgeReport report =
                retention.purgeBefore(Instant.now().minus(7, ChronoUnit.DAYS));
        assertEquals(1, report.kvRows());
        assertEquals(1, report.recordsRows());
        assertEquals(0, count("plugin_kv", fixture.bindingId()));
        assertEquals(0, count("plugin_records", fixture.bindingId()));
        assertEquals(1, count("plugin_index_declarations", fixture.bindingId()));
        assertEquals(List.of("plugin.install", "plugin.disable", "plugin.uninstall"),
                lifecycleActions(fixture.pluginId()));
        List<String> details = purgeAuditsBetween(auditsBefore);
        assertEquals(1, details.size(), details.toString());
        assertTrue(details.get(0).contains("kv=1"), details.get(0));
        assertTrue(details.get(0).contains("records=1"), details.get(0));
        assertTrue(details.get(0).contains("graceHours=168"), details.get(0));
    }
    @Test
    void liveBindingsAreNeverReapedHoweverOldTheDataIs() {
        Fixture fixture = installedPlugin();
        ageData(fixture.bindingId(), Instant.now().minus(30, ChronoUnit.DAYS));
        retention.purgeBefore(Instant.now());
        assertEquals(1, count("plugin_kv", fixture.bindingId()));
        assertEquals(1, count("plugin_records", fixture.bindingId()));
    }
    @Test
    void kvUsesTheExplicitOrphanClockAndRecordsFallsBackToUpdatedAt() {
        drainOrphans();
        UUID workspaceId = seedWorkspace();
        UUID kvSurvives = seedOrphanKv(workspaceId, Instant.now().minus(30, ChronoUnit.DAYS),
                Instant.now());
        UUID kvReaped = seedOrphanKv(workspaceId, Instant.now(),
                Instant.now().minus(30, ChronoUnit.DAYS));
        UUID recordsAged = seedOrphanRecords(workspaceId, Instant.now().minus(30, ChronoUnit.DAYS));
        PluginDataRetentionService.PurgeReport report =
                retention.purgeBefore(Instant.now().minus(1, ChronoUnit.HOURS));
        assertEquals(1, report.kvRows());
        assertEquals(1, report.recordsRows());
        assertEquals(1, count("plugin_kv", kvSurvives),
                "a fresh orphaned_at must pin the row past the grace period");
        assertEquals(0, count("plugin_kv", kvReaped),
                "a stale orphaned_at must decide even when updated_at is fresh");
        assertEquals(0, count("plugin_records", recordsAged),
                "plugin_records has no orphaned_at, so updated_at is its only clock");
    }
    @Test
    void threeOrphansTakeTwoBoundedRunsAndTheCleanRunIsSilent() {
        drainOrphans();
        UUID workspaceId = seedWorkspace();
        for (int i = 0; i < 3; i++) {
            seedOrphanKv(workspaceId, Instant.now().minus(30, ChronoUnit.DAYS), null);
        }
        for (int i = 0; i < 3; i++) {
            seedOrphanRecords(workspaceId, Instant.now().minus(30, ChronoUnit.DAYS));
        }
        PluginDataRetentionService.PurgeReport first = retention.purgeBefore(Instant.now());
        assertEquals(2, first.kvRows());
        assertEquals(2, first.recordsRows());
        assertTrue(first.capped(), "a full batch with the budget exhausted must report capped");
        PluginDataRetentionService.PurgeReport second = retention.purgeBefore(Instant.now());
        assertEquals(1, second.kvRows());
        assertEquals(1, second.recordsRows());
        assertFalse(second.capped(), "the short batch proves both tables drained");
        int auditsBefore = countPurgeAudits();
        PluginDataRetentionService.PurgeReport third = retention.purgeBefore(Instant.now());
        assertEquals(0, third.totalRows());
        assertEquals(0, purgeAuditsBetween(auditsBefore).size(),
                "a no-op run must not audit");
    }
    private record Fixture(String pluginId, String digest, UUID workspaceId, UUID bindingId) {
    }
    private Fixture uninstalledPlugin() {
        Fixture fixture = installedPlugin();
        jdbc.update("DELETE FROM plugin_bindings WHERE id = ?", fixture.bindingId());
        catalog.uninstall(fixture.pluginId(), null, fixture.workspaceId().toString());
        return fixture;
    }
    private Fixture installedPlugin() {
        UUID workspaceId = seedWorkspace();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String pluginId = "official.retention-" + suffix;
        writePackage(pluginId);
        Plugin plugin = catalog.install("official/retention-" + suffix, null,
                workspaceId.toString());
        catalog.setEnabled(pluginId, false, null, workspaceId.toString());
        UUID bindingId = seedBinding(plugin, workspaceId);
        insertKv(bindingId, Instant.now(), null);
        insertRecords(bindingId, Instant.now());
        jdbc.update("INSERT INTO plugin_index_declarations (binding_id, collection, index_name,"
                        + " fields, state, applied_at) VALUES (?, 'docs', 'idx_a', ARRAY['a'],"
                        + " 'applied', NOW())",
                bindingId);
        return new Fixture(plugin.getId(), plugin.getDigest(), workspaceId, bindingId);
    }
    private UUID seedWorkspace() {
        UUID workspaceId = UUID.randomUUID();
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)", workspaceId,
                "retention-ws-" + workspaceId);
        return workspaceId;
    }
    private UUID seedBinding(Plugin plugin, UUID workspaceId) {
        UUID bindingId = UUID.randomUUID();
        jdbc.update("INSERT INTO plugin_bindings (id, plugin_id, digest, version, workspace_id,"
                        + " state) VALUES (?, ?, ?, ?, ?, 'disabled')",
                bindingId, plugin.getId(), plugin.getDigest(), plugin.getVersion(), workspaceId);
        return bindingId;
    }
    private UUID seedOrphanKv(UUID workspaceId, Instant updatedAt, Instant orphanedAt) {
        UUID bindingId = UUID.randomUUID();
        insertKv(bindingId, updatedAt, orphanedAt);
        return bindingId;
    }
    private UUID seedOrphanRecords(UUID workspaceId, Instant updatedAt) {
        UUID bindingId = UUID.randomUUID();
        insertRecords(bindingId, updatedAt);
        return bindingId;
    }
    private void insertKv(UUID bindingId, Instant updatedAt, Instant orphanedAt) {
        jdbc.update("INSERT INTO plugin_kv (binding_id, namespace, key, value, orphaned_at,"
                        + " updated_at) VALUES (?, 'docs', 'k', '{}'::jsonb, ?, ?)",
                bindingId, timestamp(orphanedAt), timestamp(updatedAt));
    }
    private void insertRecords(UUID bindingId, Instant updatedAt) {
        jdbc.update("INSERT INTO plugin_records (binding_id, collection, id, doc, updated_at)"
                        + " VALUES (?, 'docs', 'r1', '{\"a\":1}'::jsonb, ?)",
                bindingId, timestamp(updatedAt));
    }
    private void ageData(UUID bindingId, Instant at) {
        jdbc.update("UPDATE plugin_kv SET updated_at = ? WHERE binding_id = ?",
                timestamp(at), bindingId);
        jdbc.update("UPDATE plugin_records SET updated_at = ? WHERE binding_id = ?",
                timestamp(at), bindingId);
    }
    private void drainOrphans() {
        for (int run = 0; run < 50; run++) {
            if (retention.purgeBefore(Instant.now()).totalRows() == 0) {
                return;
            }
        }
        throw new IllegalStateException("orphan drain did not converge");
    }
    private int count(String table, UUID bindingId) {
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE binding_id = ?", Integer.class, bindingId);
        return rows == null ? 0 : rows;
    }
    private List<String> lifecycleActions(String pluginId) {
        return jdbc.queryForList("SELECT action FROM audit_logs WHERE resource_id = ?"
                + " ORDER BY created_at, action", String.class, pluginId);
    }
    private int countPurgeAudits() {
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action = 'plugin.purge'",
                Integer.class);
        return rows == null ? 0 : rows;
    }
    private List<String> purgeAuditsBetween(int before) {
        List<String> details = jdbc.queryForList(
                "SELECT details FROM audit_logs WHERE action = 'plugin.purge'"
                        + " ORDER BY created_at, id", String.class);
        return details.size() > before ? details.subList(before, details.size()) : List.of();
    }
    private static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
    private static Path createPackageRoot() {
        try {
            return Files.createTempDirectory("xihe-plugin-retention-");
        } catch (IOException e) {
            throw new IllegalStateException("cannot create the plugin package root", e);
        }
    }
    private static void writePackage(String pluginId) {
        String suffix = pluginId.substring("official.retention-".length());
        Path directory = PACKAGE_ROOT.resolve("official/retention-" + suffix);
        try {
            Files.createDirectories(directory);
            ObjectNode node = MAPPER.createObjectNode();
            node.put("manifestVersion", "1");
            node.put("id", pluginId);
            node.put("version", "1.0.0");
            node.put("source", "builtin");
            node.put("title", pluginId);
            node.putObject("runtime").put("kind", "mcp-http")
                    .put("endpoint", "https://plugins.example.test/mcp");
            node.putArray("actions").addObject().put("name", "demo.echo")
                    .put("actionClass", "read");
            node.putArray("requestedAtoms").add("plugin:invoke");
            node.putObject("compatibility").put("xhApi", "1.4");
            node.put("digest", PluginManifestValidator.computeDigest(node));
            Files.writeString(directory.resolve("manifest.json"),
                    MAPPER.writeValueAsString(node), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot write plugin fixture " + pluginId, e);
        }
    }
}
