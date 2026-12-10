package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpBudgetRecordSnapshotTest {

    @Test
    void detailedSnapshotSeparatesConfiguredEffectiveUsedAndRemaining() {
        UUID workspace = UUID.randomUUID();
        UUID scope = UUID.randomUUID();
        McpBudgetStore store = mock(McpBudgetStore.class);
        McpBudgetCapResolver resolver = mock(McpBudgetCapResolver.class);
        McpBudgetRecordService ledger = new McpBudgetRecordService(store, resolver,
                mock(PlatformTransactionManager.class), mock(AuditLogger.class),
                mock(McpBudgetSoftThresholdAuditor.class));

        McpBudgetTypes.DetailedCaps caps = new McpBudgetTypes.DetailedCaps("srv", "month",
                Instant.parse("2026-12-01T00:00:00Z"),
                List.of(new McpBudgetTypes.DetailedLayer("instance", scope, "srv",
                        10L, 1_000L, 80, 8L, 500L, 80, "instance", "instance")),
                3, 8);
        when(resolver.resolveDetailed(org.mockito.ArgumentMatchers.eq("srv"),
                org.mockito.ArgumentMatchers.eq(workspace),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(Instant.class)))
                .thenReturn(caps);
        when(store.readLayer(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("srv"),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(new McpBudgetTypes.Reading("instance", "srv",
                        8L, null, 500L, 7L, 0L, 100L));

        McpBudgetTypes.Snapshot snapshot = ledger.detailedSnapshot(workspace, "srv", null, null);

        McpBudgetTypes.SnapshotLayer layer = snapshot.layers().get(0);
        assertEquals(10L, layer.calls().configured());
        assertEquals(8L, layer.calls().effective());
        assertEquals(7L, layer.calls().used());
        assertEquals(1L, layer.calls().remaining());
        assertEquals("instance", layer.calls().sourceLayer());
        assertEquals(400L, layer.bytes().remaining());
        assertTrue(layer.softThresholdTriggered());
    }
}
