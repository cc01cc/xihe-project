package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessImportControllerTest {

    private static final UUID OWNER = UUID.fromString(
            "11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE = UUID.fromString(
            "22222222-2222-4222-8222-222222222222");

    private final InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
    private final RequesterAuthority authority = mock(RequesterAuthority.class);
    private final AuditLogger audit = mock(AuditLogger.class);

    @BeforeEach
    void setUp() {
        TenantContext.clear();
        TenantContext.setUserId(OWNER.toString());
        TenantContext.setWorkspaceId(WORKSPACE.toString());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void noConfiguredAdapterReturnsTyped501() throws Exception {
        MockMvc mvc = mvc(Stream.empty());

        mvc.perform(post("/api/v1/harness/imports"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.code").value("HARNESS_ADAPTER_UNAVAILABLE"));
    }

    @Test
    void oneAdapterImportsWithoutRequiringSourceKind() throws Exception {
        MockMvc mvc = mvc(Stream.of(HarnessImportFixture.single()));

        MvcResult pending = mvc.perform(post("/api/v1/harness/imports"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceKind").value("fixture"))
                .andExpect(jsonPath("$.listed").value(1))
                .andExpect(jsonPath("$.imported").value(1))
                .andExpect(jsonPath("$.failed").value(0));

        assertEquals(1, store.sessionCount());
    }

    @Test
    void multipleAdaptersRequireSourceKind() throws Exception {
        HarnessSourceAdapter first = HarnessImportFixture.single();
        HarnessSourceAdapter second = new HarnessSourceAdapter() {
            @Override
            public String sourceKind() {
                return "other";
            }

            @Override
            public String sourceId() {
                return "other-source";
            }

            @Override
            public String label() {
                return "Other";
            }

            @Override
            public java.util.List<SessionDescriptor> listSessions() {
                return java.util.List.of();
            }

            @Override
            public SessionPreview preview(String sourceSessionId) {
                return new SessionPreview(sourceSessionId, 0, 0);
            }

            @Override
            public SessionPayload read(String sourceSessionId) {
                return null;
            }
        };
        MockMvc mvc = mvc(Stream.of(first, second));

        mvc.perform(post("/api/v1/harness/imports"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("HARNESS_SOURCE_KIND_REQUIRED"));
    }

    @Test
    void unknownSourceKindReturnsTyped404() throws Exception {
        MockMvc mvc = mvc(Stream.of(HarnessImportFixture.single()));

        mvc.perform(post("/api/v1/harness/imports").param("sourceKind", "missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HARNESS_SOURCE_UNAVAILABLE"));
    }

    @Test
    void missingWorkspaceContextReturns400BeforeImport() throws Exception {
        TenantContext.setWorkspaceId(null);
        MockMvc mvc = mvc(Stream.of(HarnessImportFixture.single()));

        mvc.perform(post("/api/v1/harness/imports"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WORKSPACE_CONTEXT_REQUIRED"));
    }

    @Test
    void successfulImportRunsOffTheRequestThread() throws Exception {
        AtomicReference<Thread> requestThread = new AtomicReference<>();
        AtomicReference<Thread> scanThread = new AtomicReference<>();
        HarnessSourceAdapter adapter = new HarnessSourceAdapter() {
            @Override
            public String sourceKind() {
                return "thread-fixture";
            }

            @Override
            public String sourceId() {
                return "thread-source";
            }

            @Override
            public String label() {
                return "Thread fixture";
            }

            @Override
            public List<SessionDescriptor> listSessions() {
                scanThread.set(Thread.currentThread());
                return List.of(new SessionDescriptor(
                        "s1", "Thread session", "cursor-1", "hash-v1",
                        Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "/fixture"));
            }

            @Override
            public SessionPreview preview(String sourceSessionId) {
                return new SessionPreview(sourceSessionId, 1, 0);
            }

            @Override
            public SessionPayload read(String sourceSessionId) {
                return new SessionPayload(
                        listSessions().getFirst(),
                        List.of(new SourceEvent(
                                "e1", 1, "user", "message", "thread event", null,
                                Instant.EPOCH, "hash-e1", List.of())));
            }
        };
        MockMvc mvc = mvc(Stream.of(adapter));

        requestThread.set(Thread.currentThread());
        MvcResult pending = mvc.perform(post("/api/v1/harness/imports"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(pending)).andExpect(status().isOk());

        assertTrue(scanThread.get().isVirtual(),
                "harness scan must run on a virtual worker thread");
        assertTrue(scanThread.get() != requestThread.get(),
                "harness scan must not run on the request thread");
    }

    private MockMvc mvc(Stream<HarnessSourceAdapter> adapters) {
        HarnessAdapterRegistry registry = new HarnessAdapterRegistry(adapters.toList());
        return MockMvcBuilders
                .standaloneSetup(new HarnessImportController(
                        store, registry, authority, audit, null,
                   mock(MultiuserUsageService.class), null, null, null))
                .setControllerAdvice(new ProblemDetailsHandler(5_000))
                .build();
    }
}
