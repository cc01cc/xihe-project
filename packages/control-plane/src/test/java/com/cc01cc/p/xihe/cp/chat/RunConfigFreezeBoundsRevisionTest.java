package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigEffectiveBounds;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry;
import com.cc01cc.p.xihe.cp.config.ConfigLayerBoundsService;
import com.cc01cc.p.xihe.cp.config.ConfigLayerResolver;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacePermissionRootsService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1860: a Session document is reusable until an effective bound changes; only then does
 * admission recompute it. This test drives the real {@code admissionSnapshot} seam, not a
 * reimplementation of the check.
 */
class RunConfigFreezeBoundsRevisionTest {

    private static final String DOMAIN = "agent-config";
    private static final String KEY = "runMaxTokens";

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void unchangedBoundsKeepTheFrozenDocument() {
        Fixture fixture = fixture("500000");
        when(fixture.bounds.effective(eq(fixture.declaration), eq(fixture.user),
                eq(fixture.workspace))).thenReturn(fixture.effective);

        fixture.session.setConfigSnapshot(snapshot(fixture.effective.revision()));
        var before = fixture.session.getConfigSnapshot();

        assertSame(before, fixture.freeze.admissionSnapshot(fixture.session));
        verify(fixture.snapshots, never()).compute(any(), any(), any());
    }

    @Test
    void changedBoundsRecomputeOnlyAtTheNextAdmission() {
        Fixture fixture = fixture("500000");
        fixture.session.setConfigSnapshot(snapshot("older-bound-revision"));
        when(fixture.bounds.effective(eq(fixture.declaration), eq(fixture.user),
                eq(fixture.workspace))).thenReturn(fixture.effective);
        when(fixture.snapshots.compute(eq(fixture.user.toString()),
                eq(fixture.workspace.toString()), eq(fixture.session.getId())))
                .thenReturn(snapshot(fixture.effective.revision()));

        var recomputed = fixture.freeze.admissionSnapshot(fixture.session);

        assertEquals(fixture.effective.revision(),
                recomputed.path("bounds").path(DOMAIN + "." + KEY).asText());
        assertEquals(recomputed.toString(), fixture.session.getConfigSnapshot().toString());
        verify(fixture.snapshots).compute(eq(fixture.user.toString()),
                eq(fixture.workspace.toString()), eq(fixture.session.getId()));
    }

    private Fixture fixture(String max) {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        Session session = new Session(workspaceId.toString(), userId.toString(), "bounds");
        session.setId(UUID.randomUUID());

        ConfigKeyRegistry.KeyDecl declaration = new ConfigKeyRegistry.KeyDecl(
                DOMAIN + "." + KEY, KEY, "int",
                json.getNodeFactory().numberNode(500000),
                new ConfigKeyRegistry.Constraint(BigDecimal.ZERO, null, null, null, null, null,
                        "reject", null),
                Set.of("instance", "user", "workspace", "workspace-default"),
                true, false, true, true);
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(declaration,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_INSTANCE, "-", null, new BigDecimal(max),
                        null, null, null, "reject")));

        ConfigKeyRegistry registry = mock(ConfigKeyRegistry.class);
        when(registry.all()).thenReturn(List.of(declaration));
        when(registry.sessionSurface(DOMAIN, KEY)).thenReturn(true);

        ConfigLayerBoundsService bounds = mock(ConfigLayerBoundsService.class);
        SessionConfigSnapshotService snapshots = mock(SessionConfigSnapshotService.class);

        RunConfigFreeze freeze = new RunConfigFreeze(
                mock(WorkspaceAgentRepository.class),
                mock(SessionParticipantRepository.class),
                mock(GrantPrincipalPathResolver.class),
                mock(WorkspacePermissionRootsService.class),
                json);
        ReflectionTestUtils.setField(freeze, "sessionSnapshots", snapshots);
        ReflectionTestUtils.setField(freeze, "boundsService", bounds);
        ReflectionTestUtils.setField(freeze, "registry", registry);
        return new Fixture(freeze, snapshots, bounds, registry, declaration, effective,
                session, userId, workspaceId);
    }

    private ObjectNode snapshot(String revision) {
        ObjectNode document = json.createObjectNode();
        document.put("digest", "digest-" + revision);
        document.put("boundsRevision", revision);
        document.set("bounds", json.createObjectNode().put(DOMAIN + "." + KEY, revision));
        document.set("values", json.createObjectNode());
        return document;
    }

    private record Fixture(RunConfigFreeze freeze,
                           SessionConfigSnapshotService snapshots,
                           ConfigLayerBoundsService bounds,
                           ConfigKeyRegistry registry,
                           ConfigKeyRegistry.KeyDecl declaration,
                           ConfigEffectiveBounds effective,
                           Session session,
                           UUID user,
                           UUID workspace) {
    }
}
