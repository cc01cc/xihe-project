package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * task-2031: the typed manifest face over a real Spring MVC binding.
 *
 * <p>The launcher subprocess is mocked because its own read/write behaviour is covered by
 * {@code launcher-security-behavior.test.mjs}; this class pins the CP boundary: the instance id
 * never comes from the body, missing/stale expectations are 409, unknown fields are 400 with the
 * RFC 9457 shape, and a successful write records the before/after hashes without host paths.</p>
 */
class InstanceManifestHttpTest {

    private static final String MANIFEST = "/api/v1/instance/manifest";
    private static final UUID ACTOR =
            UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID INSTANCE =
            UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final String BEFORE_SHA =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AFTER_SHA =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LauncherManifestCommand launcher = mock(LauncherManifestCommand.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final RequesterAuthority authority = mock(RequesterAuthority.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TenantContext.setUserId(ACTOR.toString());
        mvc = MockMvcBuilders
                .standaloneSetup(new InstanceManifestController(
                        new InstanceManifestService(launcher, audit), authority, objectMapper))
                .setControllerAdvice(new ProblemDetailsHandler(5_000))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void readRequiresReadAtomAndReturnsTheTypedViewWithAStrongEtag() throws Exception {
        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(false);
        mvc.perform(get(MANIFEST))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verify(launcher, org.mockito.Mockito.never()).read();

        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read()).thenReturn(view(4, BEFORE_SHA, "before"));
        mvc.perform(get(MANIFEST))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"" + BEFORE_SHA + "\""))
                .andExpect(jsonPath("$.instanceId").value(INSTANCE.toString()))
                .andExpect(jsonPath("$.schemaVersion").value(1))
                .andExpect(jsonPath("$.revision").value(4))
                .andExpect(jsonPath("$.sha256").value(BEFORE_SHA))
                .andExpect(jsonPath("$.storageRoots[0].rootId").value("default"))
                .andExpect(jsonPath("$.dataRoot").value("G:/data/xihe"));
    }

    @Test
    void missingExpectationIsAConflictAndNeverWrites() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"new description\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_CONFLICT"));
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void staleRevisionIsAConflictWithStableProblemBody() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read("3")).thenThrow(new com.cc01cc.p.xihe.cp.config.CpApiException(
                HttpStatus.CONFLICT, "INSTANCE_MANIFEST_CONFLICT",
                "The instance manifest changed since the supplied revision/sha256"));

        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"description\":\"new description\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_CONFLICT"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void validWriteUsesTheExpectationAndRecordsHashesWithoutHostPath() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read("sha256:" + BEFORE_SHA)).thenReturn(view(4, BEFORE_SHA, "before"));
        when(launcher.write(any())).thenReturn(view(5, AFTER_SHA, "after"));

        mvc.perform(patch(MANIFEST)
                        .header("If-Match", "\"" + BEFORE_SHA + "\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedRevision":4,"description":"after","purpose":"ops",
                                 "labels":{"team":"infra"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"" + AFTER_SHA + "\""))
                .andExpect(jsonPath("$.revision").value(5))
                .andExpect(jsonPath("$.sha256").value(AFTER_SHA));

        ArgumentCaptor<LauncherManifestCommand.WriteRequest> request =
                ArgumentCaptor.forClass(LauncherManifestCommand.WriteRequest.class);
        verify(launcher).write(request.capture());
        assertEquals("sha256:" + BEFORE_SHA, request.getValue().expected());
        assertEquals("after", request.getValue().description());
        assertEquals("ops", request.getValue().purpose());
        assertEquals(List.of("team=infra"), request.getValue().labelsAdd());
        assertTrue(request.getValue().storageRootAdds().isEmpty());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(ACTOR.toString()), isNull(),
                eq("instance_manifest_write"), eq("instance_manifest"),
                eq(INSTANCE.toString()), detail.capture());
        assertTrue(detail.getValue().contains("beforeSha256=" + BEFORE_SHA));
        assertTrue(detail.getValue().contains("afterSha256=" + AFTER_SHA));
        assertTrue(detail.getValue().contains("beforeRevision=4"));
        assertTrue(detail.getValue().contains("afterRevision=5"));
        assertFalse(detail.getValue().contains("C:\\"),
                "the audit detail must never carry a host path");
    }

    @Test
    void unknownTopLevelFieldIsInvalidRequest() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":4,\"instanceId\":\""
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value(
                        org.hamcrest.Matchers.containsString("instanceId")));
        verify(launcher, org.mockito.Mockito.never()).read(anyString());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void writeWithoutWriteAtomIsForbidden() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(false);
        mvc.perform(patch(MANIFEST)
                        .header("If-Match", "\"" + BEFORE_SHA + "\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verify(launcher, org.mockito.Mockito.never()).read(anyString());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void launcherUnavailableIsServiceUnavailable() throws Exception {
        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read()).thenThrow(new com.cc01cc.p.xihe.cp.config.CpApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "INSTANCE_MANIFEST_UNAVAILABLE",
                "XIHE_LAUNCHER_JAR and XIHE_INSTALL_DIR are not injected"));
        mvc.perform(get(MANIFEST))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_UNAVAILABLE"));
    }

    private static InstanceManifestWire.View view(long revision, String sha, String description) {
        return new InstanceManifestWire.View(
                1, INSTANCE, "ops", description, "G:/data/xihe",
                new InstanceManifestWire.Versions("1.0.0", "17", "24", "1.0"),
                new InstanceManifestWire.Ports(3000, 8080, 8081, 8082, 5432),
                List.of(new InstanceManifestWire.StorageRoot(
                        "default", "primary", "G:/data/xihe/blobs", 0, 0, true)),
                Map.of("team", "infra"),
                List.of(new InstanceManifestWire.Note(
                        "note-1", null, "hello", "admin", "2026-12-07T00:00:00Z")),
                revision, sha, "2026-12-06T00:00:00Z", "2026-12-07T00:00:00Z");
    }
}
