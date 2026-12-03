package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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

        mvc.perform(post("/api/v1/harness/imports"))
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

    private MockMvc mvc(Stream<HarnessSourceAdapter> adapters) {
        @SuppressWarnings("unchecked")
        ObjectProvider<HarnessSourceAdapter> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenAnswer(ignored -> adapters);
        return MockMvcBuilders
                .standaloneSetup(new HarnessImportController(store, provider, authority, audit))
                .setControllerAdvice(new ProblemDetailsHandler(5_000))
                .build();
    }
}
