package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * task-1545 (DEV-018 §5.2): fires one durable audit row when a layer crosses its soft_pct.
 *
 * <p>The threshold never changes the verdict: the strict cap test stays in
 * {@link McpBudgetStore#reserveLayer}. Only the first crossing inside one budget window is
 * recorded, keyed by (workspace, server, window, threshold), so a later call in the same window
 * cannot flood the audit stream.</p>
 */
@Service
public class McpBudgetSoftThresholdAuditor {

    static final String ACTION = "mcp_budget_soft_threshold";
    private static final Logger logger =
            LoggerFactory.getLogger(McpBudgetSoftThresholdAuditor.class);

    private final McpBudgetStore store;
    private final AuditLogger audit;
    private final TransactionTemplate newTransaction;

    public McpBudgetSoftThresholdAuditor(McpBudgetStore store, AuditLogger audit,
                                         PlatformTransactionManager transactionManager) {
        this.store = store;
        this.audit = audit;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void afterSettle(McpBudgetTypes.Caps caps, McpBudgetTypes.Reservation reservation,
                            List<McpBudgetTypes.Reading> readings) {
        try {
            newTransaction.executeWithoutResult(status -> recordCrossings(caps, reservation, readings));
        } catch (RuntimeException auditFailure) {
            // DEV-018 §5.2: the soft threshold only warns. A failed audit row must never turn a
            // settled, successful tool call into an error.
            logger.warn("[MCP_BUDGET] event=soft_threshold_audit_failed server={} window={} "
                            + "failureType={}", caps.serverName(), caps.windowStart(),
                    auditFailure.getClass().getSimpleName());
        }
    }

    private void recordCrossings(McpBudgetTypes.Caps caps, McpBudgetTypes.Reservation reservation,
                                 List<McpBudgetTypes.Reading> readings) {
        String workspace = store.existingAuditWorkspace(reservation.workspaceId());
        if (workspace == null) {
            return;
        }
        store.lockSoftThreshold(workspace, caps.windowStart());
        List<String> emitted = store.softThresholdAuditDetails(workspace, caps.windowStart());
        for (int index = 0; index < caps.layers().size(); index++) {
            McpBudgetTypes.Layer layer = caps.layers().get(index);
            McpBudgetTypes.Reading reading = readings.get(index);
            String metric = crossedMetric(layer, reading);
            if (metric == null) {
                continue;
            }
            boolean written = recordOnce(store.existingAuditUser(reservation.principalId()),
                    workspace, caps, layer, metric, reading, emitted);
            if (written) {
                emitted.add("serverName=" + AuditLogger.escapeField(caps.serverName())
                        + ";level=" + AuditLogger.escapeField(layer.kind())
                        + ";scopeId=" + layer.scopeId() + ";softPct=" + layer.softPct() + ";");
            }
        }
    }

    /**
     * task-1545: the durable row's resource id is the window; the server name is a leading
     * {@code key=value;} field, so a prefix test on already-read detail rows is exact and needs
     * no LIKE. The same detail is also (server, level, scope, threshold) keyed, which is what
     * "one row per layer, window and threshold" means in DEV-018 §5.2.
     */
    private boolean recordOnce(String actor, String workspace, McpBudgetTypes.Caps caps,
                               McpBudgetTypes.Layer layer, String metric,
                               McpBudgetTypes.Reading reading, List<String> emitted) {
        if (emitted.stream().anyMatch(detail -> sameLayer(detail, caps, layer))) {
            return false;
        }
        audit.recordDurableChange(actor, workspace, ACTION, "mcp_budget",
                caps.windowStart().toString(),
                "serverName=" + AuditLogger.escapeField(caps.serverName())
                        + ";level=" + AuditLogger.escapeField(layer.kind())
                        + ";scopeId=" + layer.scopeId()
                        + ";softPct=" + layer.softPct()
                        + ";metric=" + metric
                        + ";used=" + used(reading, metric)
                        + ";cap=" + cap(layer, metric));
        return true;
    }

    private static boolean sameLayer(String detail, McpBudgetTypes.Caps caps,
                                     McpBudgetTypes.Layer layer) {
        if (detail == null) {
            return false;
        }
        String server = "serverName=" + AuditLogger.escapeField(caps.serverName()) + ";";
        String level = ";level=" + AuditLogger.escapeField(layer.kind()) + ";";
        return detail.startsWith(server)
                && detail.contains(level)
                && detail.contains(";scopeId=" + layer.scopeId() + ";")
                && detail.contains(";softPct=" + layer.softPct() + ";");
    }

    private static String crossedMetric(McpBudgetTypes.Layer layer,
                                        McpBudgetTypes.Reading reading) {
        if (layer.softPct() == null || layer.softPct() <= 0) {
            return null;
        }
        if (atOrOver(reading.usedCalls(), layer.capCalls(), layer.softPct())) {
            return "calls";
        }
        if (atOrOver(reading.usedBytes(), layer.capBytes(), layer.softPct())) {
            return "bytes";
        }
        return null;
    }

    private static boolean atOrOver(long used, Long cap, int softPct) {
        return cap != null && cap > 0 && used * 100L >= cap * softPct;
    }

    private static long used(McpBudgetTypes.Reading reading, String metric) {
        return "bytes".equals(metric) ? reading.usedBytes() : reading.usedCalls();
    }

    private static Long cap(McpBudgetTypes.Layer layer, String metric) {
        return "bytes".equals(metric) ? layer.capBytes() : layer.capCalls();
    }
}
