package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-2008 on a real PostgreSQL: a user's export never crosses into Agent-private or another
 * subject's rows, and a delete is a soft delete whose refs stop carrying a raw locator.
 */
class MemoryExportTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryService memoryService;
    @Autowired private MemoryExportService exportService;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private UUID otherUserId;
    private UUID principalId;
    private UUID workspaceId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        if (principalId != null) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
            principalId = null;
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
            workspaceId = null;
        }
        for (UUID subject : new UUID[] {userId, otherUserId}) {
            if (subject != null) {
                jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                        subject.toString());
                grantRepository.deleteAll(
                        grantRepository.findBySubjectTypeAndSubjectId("user", subject));
                userRepository.deleteById(subject);
            }
        }
        userId = null;
        otherUserId = null;
    }

    @Test
    void exportOnlyIncludesOwnUserAndAgentUserRows() {
        fixture(true);
        AgentMemory userRow = memoryService.remember(write(AgentMemoryService.MemoryOwner.user(userId),
                "My personal preference", "user-1"));
        AgentMemory sharedRow = memoryService.remember(write(
                AgentMemoryService.MemoryOwner.agentUser(principalId, userId),
                "Shared with my agent", "user-2"));
        memoryService.remember(write(AgentMemoryService.MemoryOwner.agent(principalId),
                "Agent private", "user-3"));
        memoryService.remember(write(AgentMemoryService.MemoryOwner.user(otherUserId),
                "Not mine", "user-4"));

        List<MemoryExportService.ExportedMemory> rows = exportService.export(userId).memories();

        assertEquals(2, rows.size());
        assertEquals(AgentMemory.OWNER_KIND_USER, rows.get(0).ownerKind());
        assertEquals(userRow.getId(), rows.get(0).id());
        assertEquals(AgentMemory.OWNER_KIND_AGENT_USER, rows.get(1).ownerKind());
        assertEquals(sharedRow.getId(), rows.get(1).id());
        assertEquals(principalId, rows.get(1).principalId());
        assertEquals(userId, rows.get(1).subjectUserId());
    }

    @Test
    void exportNeverIncludesAgentPrivateRows() {
        fixture(true);
        AgentMemory agentPrivate = memoryService.remember(write(
                AgentMemoryService.MemoryOwner.agent(principalId), "Agent-only secret", "run-1"));
        AgentMemory userRow = memoryService.remember(write(AgentMemoryService.MemoryOwner.user(userId),
                "My own note", "user-1"));

        MemoryExportService.MemoryExport exported = exportService.export(userId);

        assertEquals(1, exported.memories().size());
        assertEquals(userRow.getId(), exported.memories().getFirst().id());
        assertFalse(exported.memories().stream().anyMatch(
                row -> AgentMemory.OWNER_KIND_AGENT.equals(row.ownerKind())));
        assertFalse(exported.memories().stream().anyMatch(
                row -> agentPrivate.getContent().equals(row.content())));
    }

    @Test
    void exportOmitsLocatorRawAndSecret() {
        fixture(true);
        AgentMemory memory = memoryService.remember(write(
                AgentMemoryService.MemoryOwner.user(userId), "Release checklist note", "user-1",
                List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "docs/release.md",
                        workspaceId, null, null, "file:///srv/secret/release.md", null))));

        MemoryExportService.ExportedMemory row = exportService.export(userId).memories().getFirst();
        assertEquals(memory.getId(), row.id());
        assertEquals("Release checklist note", row.content());
        assertEquals(1, row.refs().size());
        assertEquals(MemoryRef.REF_KIND_FILE, row.refs().getFirst().refKind());
        assertFalse(row.refs().stream().anyMatch(
                exported -> exported.toString().contains("file:///srv/secret/release.md")));
    }

    @Test
    void deleteSoftDeletesAndInvalidatesRefsWithoutRemovingThem() {
        fixture(true);
        AgentMemory memory = memoryService.remember(write(
                AgentMemoryService.MemoryOwner.user(userId), "Delete this", "user-1",
                List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "docs/delete-me.md",
                        workspaceId, null, null, "file:///srv/secret/delete-me.md", null))));

        exportService.delete(userId, memory.getId());

        AgentMemory row = memories.findById(memory.getId()).orElseThrow();
        assertNotNull(row.getDeletedAt());
        Integer injectable = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM memories
                WHERE id = ? AND deleted_at IS NULL AND lifecycle_state = 'active'
                """, Integer.class, memory.getId());
        assertEquals(0, injectable.intValue(),
                "the deleted row must fail the injection predicate itself");
        assertEquals(0, exportService.export(userId).memories().size());
        assertEquals(1, memoryRefs.findByMemoryIdOrderByCreatedAtAsc(memory.getId()).size(),
                "the ref row is permission evidence and must stay");
        MemoryRef ref = memoryRefs.findByMemoryIdOrderByCreatedAtAsc(memory.getId()).getFirst();
        assertNull(ref.getLocator());
        assertNull(ref.getExcerptHash());
        assertNotNull(ref.getRefKind(), "the ref identity is what keeps the audit traceable");
    }

    @Test
    void userCannotExportOrDeleteAnotherUsersMemory() {
        fixture(true);
        AgentMemory other = memoryService.remember(write(AgentMemoryService.MemoryOwner.user(otherUserId),
                "Other user note", "user-1"));

        CpApiException otherUsersDelete = assertThrows(CpApiException.class,
                () -> exportService.delete(userId, other.getId()));
        assertEquals("MEMORY_NOT_FOUND", otherUsersDelete.getCode());
        AgentMemory stillLive = memories.findById(other.getId()).orElseThrow();
        assertNull(stillLive.getDeletedAt(), "a denied delete must have no side effect");
    }

    @Test
    void userCannotDeleteAgentPrivateMemory() {
        fixture(true);
        AgentMemory agentPrivate = memoryService.remember(write(
                AgentMemoryService.MemoryOwner.agent(principalId), "Agent private", "run-1"));

        CpApiException refused = assertThrows(CpApiException.class,
                () -> exportService.delete(userId, agentPrivate.getId()));
        assertEquals("MEMORY_NOT_FOUND", refused.getCode());
        assertNull(memories.findById(agentPrivate.getId()).orElseThrow().getDeletedAt());
    }

    private void fixture(boolean withOther) {
        User user = userRepository.saveAndFlush(new User(
                "memory-export-" + UUID.randomUUID() + "@test.com", "hash", "Memory export owner"));
        userId = user.getId();
        principalId = savePrincipal("Memory export principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory export ws", userId.toString()).getId();
        if (withOther) {
            User other = userRepository.saveAndFlush(new User(
                    "memory-export-other-" + UUID.randomUUID() + "@test.com", "hash",
                    "Memory export other"));
            otherUserId = other.getId();
        }
    }

    private AgentMemoryService.MemoryWrite write(AgentMemoryService.MemoryOwner owner, String content,
                                                 String sourceRef) {
        return write(owner, content, sourceRef, List.of());
    }

    private AgentMemoryService.MemoryWrite write(AgentMemoryService.MemoryOwner owner, String content,
                                                 String sourceRef, List<MemoryWriteService.Ref> refs) {
        return new AgentMemoryService.MemoryWrite(owner, workspaceId, content, AgentMemory.ORIGIN_UI,
                sourceRef, false, userId.toString(), refs);
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }
}
