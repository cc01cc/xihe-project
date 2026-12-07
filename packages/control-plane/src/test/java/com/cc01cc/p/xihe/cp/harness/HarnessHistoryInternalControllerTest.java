package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarnessHistoryInternalControllerTest {

    private static final UUID OWNER = UUID.fromString(
            "11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE = UUID.fromString(
            "22222222-2222-4222-8222-222222222222");
    private static final UUID RUN = UUID.fromString(
            "33333333-3333-4333-8333-333333333333");

    private final InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
    private final InMemoryHarnessIngressStore ingress = new InMemoryHarnessIngressStore();
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final RequesterAuthority authority = mock(RequesterAuthority.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final HarnessHistoryCatalogService catalog = new HarnessHistoryCatalogService(
            new HarnessHistoryReader(store), store, ingress, null, null);
    private final HarnessHistoryInternalController controller = new HarnessHistoryInternalController(
            runs, catalog, authority, audit);

    @Test
    void searchAndReadRequireTheirOwnAtoms() {
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));

        CpApiException search = assertThrows(CpApiException.class,
                () -> controller.search(RUN.toString(), "anything", null, 20));
        CpApiException read = assertThrows(CpApiException.class,
                () -> controller.read(RUN.toString(), UUID.randomUUID().toString(), true));

        assertEquals(HttpStatus.FORBIDDEN, search.getStatus());
        assertEquals(HttpStatus.FORBIDDEN, read.getStatus());
    }

    @Test
    void readAtomDoesNotImpersonateSearch() {
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));
        when(authority.holdsActionAtom(
                eq(OWNER), eq(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ), eq(WORKSPACE)))
                .thenReturn(true);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> controller.search(RUN.toString(), "anything", null, 20));

        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
    }

    @Test
    void searchAtomDoesNotImpersonateRead() {
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));
        when(authority.holdsActionAtom(
                eq(OWNER), eq(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH), eq(WORKSPACE)))
                .thenReturn(true);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> controller.read(RUN.toString(), UUID.randomUUID().toString(), true));

        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
    }

    @Test
    void readIsExplicitContextEligibleAndAuditedWithoutBody() {
        importFixture();
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));
        when(authority.holdsActionAtom(
                eq(OWNER), eq(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ), eq(WORKSPACE)))
                .thenReturn(true);

        HarnessHistoryInternalController.InternalReadResponse response =
                controller.read(RUN.toString(), store.onlySession().id().toString(), true);

        assertTrue(response.contextEligible());
        assertTrue(response.isInjected());
        assertEquals("first event", response.detail().events().getFirst().contentText());
        verify(audit).recordDurableChange(
                eq(OWNER.toString()),
                eq(WORKSPACE.toString()),
                eq("harness_history_read"),
                eq("harness_session"),
                eq(store.onlySession().id().toString()),
                any(String.class));
    }

    @Test
    void searchIsNeverContextEligible() {
        importFixture();
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));
        when(authority.holdsActionAtom(
                eq(OWNER), eq(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH), eq(WORKSPACE)))
                .thenReturn(true);

        HarnessHistoryController.SearchResponse response =
                controller.search(RUN.toString(), "first event", null, 20);

        assertFalse(response.contextEligible());
        assertFalse(response.isInjected());
        assertEquals(1, response.hits().size());
        assertFalse(response.hits().getFirst().contextEligible());
    }

    @Test
    void handlersDeclareTheMatchingPolicyAtoms() throws Exception {
        assertEquals("action:harness_history.search", policyAtom(
                "search", String.class, String.class, String.class, int.class));
        assertEquals("action:harness_history.read", policyAtom(
                "read", String.class, String.class, boolean.class));
    }

    private static String policyAtom(String method, Class<?>... parameters) throws Exception {
        Method handler = HarnessHistoryInternalController.class.getMethod(method, parameters);
        return handler.getAnnotation(PolicyChecked.class).atom();
    }

    private void importFixture() {
        store.registerUsableFile(WORKSPACE, HarnessImportFixture.MATERIALIZED_FILE_ID);
        new HarnessImportService(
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
                ingress).run(OWNER.toString(), WORKSPACE, false);
    }

    private static ChatRun run() {
        return new ChatRun(
                RUN.toString(), UUID.randomUUID().toString(), OWNER.toString(),
                WORKSPACE.toString(), "idem", "hash", "provider", "model",
                "default", "running");
    }
}
