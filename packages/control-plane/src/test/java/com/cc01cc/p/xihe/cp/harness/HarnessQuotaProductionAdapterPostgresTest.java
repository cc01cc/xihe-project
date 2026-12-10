package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * task-1853: a large attachment through the production adapter/controller path.
 *
 * <p>The adapter is the real read-only OpenCode SQLite reader; the store, materializer,
 * quota and controller are the same classes the product wires. Only the HTTP entrypoint is
 * MockMvc here so the asynchronous import worker can run against this integration context's
 * PostgreSQL and CP blob root without a second full application context.</p>
 */
class HarnessQuotaProductionAdapterPostgresTest extends AbstractIntegrationTest {

    private static final int LARGE_BYTES = 3 * 1024 * 1024;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MultiuserUsageService usage;
    @Autowired private HarnessHistoryStore history;
    @Autowired private HarnessIngressStore ingress;
    @Autowired private HarnessDomainStore domains;
    @Autowired private HarnessRawSnapshotStore rawSnapshots;
    @Autowired private FileStorageHarnessAttachmentMaterializer materializer;
    @Autowired private AuditLogger audit;
    @Autowired private RequesterAuthority authority;
    @Autowired private AuthorizationGrantRepository grants;

    private UUID owner;
    private UUID workspace;
    private Path databasePath;

    @BeforeEach
    void fixture(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        jdbc.update("DELETE FROM harness_attachment_links");
        jdbc.update("DELETE FROM harness_events");
        jdbc.update("DELETE FROM harness_sessions");
        jdbc.update("DELETE FROM harness_sources");
        jdbc.update("DELETE FROM files");
        jdbc.update("DELETE FROM blob_objects");
        owner = UUID.randomUUID();
        workspace = UUID.randomUUID();
        databasePath = tempDir.resolve("opencode.db");
        jdbc.update("INSERT INTO users (id, email, password_hash, username)"
                        + " VALUES (?, ?, 'x', ?)",
                owner, "harness-prod-" + owner + "@example.test",
                "hp-" + owner.toString().substring(0, 18));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "harness-prod-" + workspace);
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(owner);
        grant.setSubjectType("user");
        grant.setSubjectId(owner);
        grant.setSource("assigned");
        grant.setReadState("read");
        var permissions = new tools.jackson.databind.ObjectMapper().createArrayNode();
        permissions.addObject()
                .put("actionClass", "WRITE_WORKSPACE_CONTENT")
                .put("resource", "*");
        grant.setPermissions(permissions);
        grants.saveAndFlush(grant);
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy'"
                + " AND config_key = 'maxHarnessImportBytesPerUser'");
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy',"
                        + " 'maxHarnessImportBytesPerUser', '1024', 'test', now(), now())",
                UUID.randomUUID());
        createOpenCodeFixture(databasePath);
    }

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy'"
                + " AND config_key = 'maxHarnessImportBytesPerUser'");
    }

    @Test
    void largeInlineAttachmentIsRefusedByQuotaBeforeFileOrBlobIsPersisted()
            throws Exception {
        TenantContext.setUserId(owner.toString());
        TenantContext.setWorkspaceId(workspace.toString());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller())
                .build();

        MvcResult pending = mvc.perform(post("/api/v1/harness/imports")
                        .param("sourceKind", "opencode"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imported").value(1))
                .andExpect(jsonPath("$.attachmentCount").value(1))
                .andExpect(jsonPath("$.issues[0].code").value("ATTACHMENT_QUOTA_EXCEEDED"));

        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM files WHERE owner_user_id = ?"
                        + " AND kind = 'harness_attachment'",
                Integer.class, owner));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM files WHERE owner_user_id = ?"
                        + " AND filename = 'large.bin'",
                Integer.class, owner));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM blob_objects WHERE size_bytes = ?",
                Integer.class, LARGE_BYTES),
                "the refused attachment must not create a large blob");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM harness_attachment_links"
                        + " WHERE workspace_id = ? AND status = 'metadata_only'",
                Integer.class, workspace),
                "the refused attachment stays as a metadata-only reference");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM harness_attachment_links"
                        + " WHERE workspace_id = ? AND status = 'materialized'",
                Integer.class, workspace));
        assertEquals(0L, usage.usageFor(owner).harnessImportBytes());
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM harness_events WHERE workspace_id = ?",
                Integer.class, workspace), "the session's text event still imports");
        assertTrue(jdbc.queryForObject(
                "SELECT count(*) FROM harness_sessions WHERE workspace_id = ?",
                Integer.class, workspace) >= 1);
    }

    @Test
    void sameAttachmentImportsWhenTheOwnerQuotaFits() throws Exception {
        jdbc.update("UPDATE config SET config_value = '999999999'"
                + " WHERE layer = 'instance' AND domain = 'multiuser-policy'"
                + " AND config_key = 'maxHarnessImportBytesPerUser'");
        TenantContext.setUserId(owner.toString());
        TenantContext.setWorkspaceId(workspace.toString());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller())
                .build();

        MvcResult pending = mvc.perform(post("/api/v1/harness/imports")
                        .param("sourceKind", "opencode"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imported").value(1))
                .andExpect(jsonPath("$.attachmentCount").value(1));

        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM files WHERE owner_user_id = ? AND kind = 'harness_attachment'",
                Integer.class, owner));
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM harness_attachment_links"
                        + " WHERE workspace_id = ? AND status = 'materialized'",
                Integer.class, workspace));
        assertEquals(LARGE_BYTES, usage.usageFor(owner).harnessImportBytes());
    }

    private HarnessImportController controller() {
        HarnessAdapterRegistry registry = new HarnessAdapterRegistry(
                java.util.List.of(new OpenCodeHarnessSourceAdapter(databasePath)));
        return new HarnessImportController(
                history, registry, authority, audit, materializer, usage,
                ingress, domains, rawSnapshots);
    }

    private static void createOpenCodeFixture(Path db) throws Exception {
        base64Large = java.util.Base64.getEncoder().encodeToString(new byte[LARGE_BYTES]);
        HarnessSqliteFixture.create(db,
                "CREATE TABLE session_v2 (id TEXT PRIMARY KEY, title TEXT, directory TEXT,"
                        + " time_created INTEGER, time_updated INTEGER)",
                "CREATE TABLE session_message (id TEXT PRIMARY KEY, session_id TEXT,"
                        + " type TEXT, seq INTEGER, time_created INTEGER,"
                        + " time_updated INTEGER, data TEXT)",
                "INSERT INTO session_v2 VALUES ('large-ses','Large OpenCode','/work',1000,2000)");
        // A 3 MiB attachment base64s to ~4 MiB. Inlining it makes SQLite's native prepare reject
        // the statement at SQLITE_MAX_SQL_LENGTH (1 MiB), so bind the payload instead of pasting it
        // into the SQL text. The database shape is otherwise identical.
        String data = "{\"time\":{\"created\":1000},"
                + "\"text\":\"large upload\",\"files\":[{\"filename\":\"large.bin\","
                + "\"mime\":\"application/octet-stream\",\"data\":\"" + base64Large + "\"}]}";
        try (Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:" + db.toAbsolutePath().normalize());
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO session_message VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, "large-msg");
            insert.setString(2, "large-ses");
            insert.setString(3, "user");
            insert.setInt(4, 1);
            insert.setLong(5, 1000);
            insert.setLong(6, 1000);
            insert.setString(7, data);
            insert.executeUpdate();
        }
    }

    private static String base64Large;
}
