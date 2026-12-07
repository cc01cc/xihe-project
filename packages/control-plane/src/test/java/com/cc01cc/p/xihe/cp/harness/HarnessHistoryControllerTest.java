package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessHistoryControllerTest {

    private static final UUID OWNER = UUID.fromString(
            "11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE = UUID.fromString(
            "22222222-2222-4222-8222-222222222222");

    private final InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
    private final InMemoryHarnessIngressStore ingress = new InMemoryHarnessIngressStore();
    private final RequesterAuthority authority = mock(RequesterAuthority.class);

    @BeforeEach
    void setUp() {
        TenantContext.clear();
        TenantContext.setUserId(OWNER.toString());
        TenantContext.setWorkspaceId(WORKSPACE.toString());
        store.registerUsableFile(WORKSPACE, HarnessImportFixture.MATERIALIZED_FILE_ID);
        HarnessImportService service = new HarnessImportService(
                store,
                HarnessImportFixture.standard(),
                (owner, sourceKind) -> {
                },
                event -> {
                },
                null,
                null,
                Clock.systemUTC(),
                60_000L,
                ingress);
        service.run(OWNER.toString(), WORKSPACE, false);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void browseExposesVersionAndCompleteness() throws Exception {
        mvc().perform(get("/api/v1/harness/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessions[0].sourceKind").value("fixture"))
                .andExpect(jsonPath("$.sessions[0].formatVersion").value(1))
                .andExpect(jsonPath("$.sessions[0].completeness").value("full"))
                .andExpect(jsonPath("$.sessions[0].unverified").value(false))
                .andExpect(jsonPath("$.detections[1].sourceSessionId").value("s2"))
                .andExpect(jsonPath("$.detections[1].status").value("failed"));
    }

    @Test
    void searchIsMetadataOnlyAndNotContextEligible() throws Exception {
        mvc().perform(get("/api/v1/harness/history/search")
                        .param("q", "first event"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contextEligible").value(false))
                .andExpect(jsonPath("$.isInjected").value(false))
                .andExpect(jsonPath("$.hits[0].eventBodyMatched").value(true))
                .andExpect(jsonPath("$.hits[0].contextEligible").value(false))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("first event"))));
    }

    @Test
    void detailExposesEventBodiesAndAttachmentHref() throws Exception {
        String sessionId = store.onlySession().id().toString();

        mvc().perform(get("/api/v1/harness/history/sessions/" + sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events[0].contentText").value("first event"))
                .andExpect(jsonPath("$.events[1].attachments[0].href")
                        .value(org.hamcrest.Matchers.startsWith("/api/v1/files/")));
    }

    @Test
    void browseSearchAndDetectionsRequireTheSearchAtom() {
        deny(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);

        for (Runnable call : java.util.List.<Runnable>of(
                () -> controller().browse(null, null, null, null, null, null, 100),
                () -> controller().search("anything", null, 20),
                () -> controller().detections(null, 50))) {
            CpApiException refused = assertThrows(CpApiException.class, call::run);
            assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
        }
    }

    @Test
    void readAtomDoesNotImpersonateSearch() {
        allow(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);
        deny(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> controller().browse(null, null, null, null, null, null, 100));

        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
    }

    @Test
    void searchAtomDoesNotImpersonateRead() {
        allow(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        deny(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> controller().session(store.onlySession().id().toString(), false));

        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
    }

    @Test
    void heldAtomAllowsItsOwnFace() {
        allow(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        allow(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);

        assertNotNull(controller().browse(null, null, null, null, null, null, 100));
        assertNotNull(controller().search("first event", null, 20));
        assertNotNull(controller().detections(null, 50));
        assertNotNull(controller().session(store.onlySession().id().toString(), false));
    }

    @Test
    void handlersDeclareTheMatchingPolicyAtoms() throws Exception {
        assertEquals("action:harness_history.search", policyAtom(
                "browse", String.class, String.class, String.class, String.class,
                String.class, String.class, int.class));
        assertEquals("action:harness_history.read", policyAtom(
                "session", String.class, boolean.class));
        assertEquals("action:harness_history.search", policyAtom(
                "search", String.class, String.class, int.class));
        assertEquals("action:harness_history.search", policyAtom(
                "detections", String.class, int.class));
    }

    private HarnessHistoryController controller() {
        return new HarnessHistoryController(
                new HarnessHistoryCatalogService(
                        new HarnessHistoryReader(store), store, ingress, null, null),
                authority);
    }

    private void allow(String atom) {
        org.mockito.Mockito.doReturn(true).when(authority).requireActionAtom(atom);
    }

    private void deny(String atom) {
        doThrow(new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "denied"))
                .when(authority).requireActionAtom(atom);
    }

    private static String policyAtom(String method, Class<?>... parameters) throws Exception {
        Method handler = HarnessHistoryController.class.getMethod(method, parameters);
        return handler.getAnnotation(PolicyChecked.class).atom();
    }

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller()).build();
    }
}
