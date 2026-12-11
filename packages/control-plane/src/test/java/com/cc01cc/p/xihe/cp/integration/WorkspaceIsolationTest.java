package com.cc01cc.p.xihe.cp.integration;


import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.WebApplicationContext;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceIsolationTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private UserRepository userRepository;

    private MockMvc mockMvc;
    private User userA;
    private User userB;
    private Workspace ws1;
    private Workspace ws2;

    @BeforeEach
    void setUp() throws Exception {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String emailA = "user-a-" + suffix + "@test.com";
        String emailB = "user-b-" + suffix + "@test.com";
        String password = TestDataFactory.PASSWORD;

        registerUser(emailA, password, "User A");
        userA = userRepository.findByEmail(emailA).orElseThrow();
        registerUser(emailB, password, "User B");
        userB = userRepository.findByEmail(emailB).orElseThrow();

        // PLAN-0614: registration no longer provisions a workspace, so each user creates their own
        // explicitly. User A is then added to user B's workspace as EDITOR to exercise isolation.
        ws1 = workspaceFixture.ensureOwnedWorkspace(userA.getId(), "Isolation workspace A");
        ws2 = workspaceFixture.ensureOwnedWorkspace(userB.getId(), "Isolation workspace B");
        workspaceFixture.bindWorkspaceRole(ws2.getId().toString(), userA.getId().toString(), WorkspaceRole.MEMBER);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void sessionWorkspaceIsolation() {
        Session sessionInWs1 = new Session(ws1.getId().toString(), userA.getId().toString(), "Session in WS-1");
        sessionInWs1.setId(UUID.randomUUID());
        sessionRepository.save(sessionInWs1);

        Session sessionInWs2 = new Session(ws2.getId().toString(), userB.getId().toString(), "Session in WS-2");
        sessionInWs2.setId(UUID.randomUUID());
        sessionRepository.save(sessionInWs2);

        List<Session> ws1Sessions = sessionRepository
                .findByWorkspaceIdAndArchivedFalseOrderByCreatedAtDesc(ws1.getId().toString());
        assertEquals(1, ws1Sessions.size());
        assertEquals(sessionInWs1.getTitle(), ws1Sessions.get(0).getTitle());

        List<Session> ws2Sessions = sessionRepository
                .findByWorkspaceIdAndArchivedFalseOrderByCreatedAtDesc(ws2.getId().toString());
        assertEquals(1, ws2Sessions.size());
        assertEquals(sessionInWs2.getTitle(), ws2Sessions.get(0).getTitle());

        assertTrue(ws2Sessions.stream().noneMatch(s -> s.getId().equals(sessionInWs1.getId())));
        assertTrue(ws1Sessions.stream().noneMatch(s -> s.getId().equals(sessionInWs2.getId())));
    }

    @Test
    void tenantContextWorkspaceSwitch() {
        TenantContext.setWorkspaceId(ws1.getId().toString());
        TenantContext.setWorkspaceRole(WorkspaceRole.OWNER.name());

        assertAll("ws-1 context",
            () -> assertEquals(ws1.getId().toString(), TenantContext.getWorkspaceId()),
            () -> assertEquals(WorkspaceRole.OWNER.name(), TenantContext.getWorkspaceRole())
        );

        TenantContext.clear();
        assertNull(TenantContext.getWorkspaceId());
        assertNull(TenantContext.getWorkspaceRole());

        TenantContext.setWorkspaceId(ws2.getId().toString());
        TenantContext.setWorkspaceRole(WorkspaceRole.EDITOR.name());

        assertAll("ws-2 context",
            () -> assertEquals(ws2.getId().toString(), TenantContext.getWorkspaceId()),
            () -> assertEquals(WorkspaceRole.EDITOR.name(), TenantContext.getWorkspaceRole())
        );

        TenantContext.clear();
    }

    @Test
    void workspaceRoleResolution() {
        String roleA = workspaceService.resolveWorkspaceRole(ws1.getId().toString(), userA.getId().toString());
        assertEquals(WorkspaceRole.OWNER.name(), roleA);

        String roleB = workspaceService.resolveWorkspaceRole(ws2.getId().toString(), userB.getId().toString());
        assertEquals(WorkspaceRole.OWNER.name(), roleB);

        // user-a is a member of ws-2 (added in setUp) but not the owner.
        String roleAInWs2 = workspaceService.resolveWorkspaceRole(ws2.getId().toString(), userA.getId().toString());
        assertEquals(WorkspaceRole.EDITOR.name(), roleAInWs2);

        // user-b is not a member of ws-1.
        assertNull(workspaceService.resolveWorkspaceRole(ws1.getId().toString(), userB.getId().toString()));
    }

    @Test
    void memberCannotAccessOwnerWorkspace() {
        String roleB = workspaceService.resolveWorkspaceRole(ws1.getId().toString(), userB.getId().toString());
        assertNull(roleB, "user-b should have no role in ws-1");
    }

    @Test
    void jwtTokenWithWorkspaceContextIsValid() {
        String token = TestDataFactory.createWorkspaceToken(
                userA.getId().toString(), "user-a@test.com", "USER", ws1.getId().toString(), 0);
        assertNotNull(token);
        assertTrue(TestDataFactory.tokenProvider().validateToken(token));
        assertEquals(userA.getId().toString(), TestDataFactory.tokenProvider().getUserIdFromToken(token));
        assertEquals(ws1.getId().toString(), TestDataFactory.tokenProvider().getWorkspaceIdFromToken(token));
    }

    @Test
    void registeredUserTokenHasUserLevelClaimAndDefaultWorkspace() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "token-null-ws-" + suffix + "@test.com";
        AuthResponse response = registerAndExtractAuth(email, TestDataFactory.PASSWORD, "Token Test");
        assertNotNull(response.getAccessToken());
        assertTrue(TestDataFactory.tokenProvider().validateToken(response.getAccessToken()));
        // PLAN-0559: access tokens stay user-level. 2026-12-11: the automatic
        // registration workspace was reverted (2029e63bb -> 4a433433f), so the
        // response must not report a workspace id for a regular registration.
        assertNull(TestDataFactory.tokenProvider().getWorkspaceIdFromToken(response.getAccessToken()));
        assertNull(response.getWorkspaceId(), "regular registration stays on the blank-start path");
    }

    @Test
    void crossWorkspaceSessionQueryReturnsEmpty() {
        Session sessionInWs1 = new Session(ws1.getId().toString(), userA.getId().toString(), "WS-1 exclusive");
        sessionInWs1.setId(UUID.randomUUID());
        sessionRepository.save(sessionInWs1);

        List<Session> ws2Sessions = sessionRepository
                .findByWorkspaceIdAndArchivedFalseOrderByCreatedAtDesc(ws2.getId().toString());
        Optional<String> matched = ws2Sessions.stream()
                .map(s -> s.getId().toString())
                .filter(id -> id.equals(sessionInWs1.getId().toString()))
                .findAny();
        assertTrue(matched.isEmpty(), "ws-2 query must not return sessions from ws-1");
    }

    @Test
    void workspaceHeaderDrivesIsolationAndRoleMatrix() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ownerEmail = "matrix-owner-" + suffix + "@test.com";
        String memberEmail = "matrix-member-" + suffix + "@test.com";
        AuthResponse owner = registerAndExtractAuth(ownerEmail, TestDataFactory.PASSWORD, "Matrix Owner");
        AuthResponse member = registerAndExtractAuth(memberEmail, TestDataFactory.PASSWORD, "Matrix Member");
        // PLAN-0614: the owner's workspace is created explicitly by the fixture.
        String ownerWorkspace = workspaceFixture
                .ensureOwnedWorkspace(UUID.fromString(owner.getUser().getId()), "Isolation matrix workspace")
                .getId().toString();
        String memberId = jwtTokenProvider.getUserIdFromToken(member.getAccessToken());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(memberId, null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        // A user with no membership cannot enter another workspace via the header.
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + member.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("WORKSPACE_FORBIDDEN"));

        // VIEWER can read but not write.
        workspaceFixture.bindWorkspaceRole(ownerWorkspace, memberId, WorkspaceRole.VIEWER);
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + member.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/workspaces/" + ownerWorkspace + "/imports")
                        .header("Authorization", "Bearer " + member.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("WORKSPACE_READ_ONLY"));

        // EDITOR can write content but cannot manage workspace lifecycle.
        workspaceFixture.bindWorkspaceRole(ownerWorkspace, memberId, WorkspaceRole.EDITOR);
        int editorWriteStatus = mockMvc.perform(post("/api/v1/workspaces/" + ownerWorkspace + "/imports")
                        .header("Authorization", "Bearer " + member.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn().getResponse().getStatus();
        assertNotEquals(403, editorWriteStatus, "EDITOR should pass the workspace write gate");
        mockMvc.perform(patch("/api/v1/workspaces/" + ownerWorkspace)
                        .header("Authorization", "Bearer " + member.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Editor Rename\"}"))
                .andExpect(status().isForbidden());

        // OWNER can manage the workspace.
        mockMvc.perform(patch("/api/v1/workspaces/" + ownerWorkspace)
                        .header("Authorization", "Bearer " + owner.getAccessToken())
                        .header("X-Workspace-Id", ownerWorkspace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Owner Rename\"}"))
                .andExpect(status().isOk());
    }

    private void registerUser(String email, String password, String name) throws Exception {
        RegisterRequest request = new RegisterRequest(email, password, name);
        mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());
    }

    private AuthResponse registerAndExtractAuth(String email, String password, String name) throws Exception {
        RegisterRequest request = new RegisterRequest(email, password, name);
        String json = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return objectMapper.readValue(json, AuthResponse.class);
    }
}
