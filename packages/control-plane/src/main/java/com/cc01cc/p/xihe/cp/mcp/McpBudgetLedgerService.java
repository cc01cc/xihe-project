package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * task-1524 (DEV-018 §3): the reserve -> settle/release state machine.
 *
 * <p>Reservation is one REQUIRES_NEW transaction. Every node of the session path gets a
 * conditional increment in fixed order (instance -> workspace -> session* -> run); a zero-row
 * update rolls the whole transaction back and reports that level. Settle refunds the estimate
 * and books the actual cost; release refunds the estimate without booking anything. Rejections
 * still write an audit entry (outcome=rejected, zero cost) so over-cap attempts are visible.</p>
 */
@Service
public class McpBudgetLedgerService {

    private static final Logger logger = LoggerFactory.getLogger(McpBudgetLedgerService.class);

    private final McpBudgetStore store;
    private final McpBudgetCapResolver resolver;
    private final TransactionTemplate newTransaction;
    private final AuditLogger audit;
    private final McpBudgetSoftThresholdAuditor softThreshold;

    public McpBudgetLedgerService(McpBudgetStore store, McpBudgetCapResolver resolver,
                                  PlatformTransactionManager transactionManager, AuditLogger audit,
                                  McpBudgetSoftThresholdAuditor softThreshold) {
        this.store = store;
        this.resolver = resolver;
        this.audit = audit;
        this.softThreshold = softThreshold;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public UUID reserve(UUID operationItemId, UUID workspaceId, String serverName,
                        UUID principalId, UUID runId, McpBudgetSessionPath path,
                        McpBudgetTypes.Estimate estimate) {
        if (estimate == null) {
            throw invalid("estimate is required");
        }
        if (operationItemId == null) {
            throw invalid("operationItemId is required");
        }
        McpBudgetSessionPath sessionPath = path == null ? McpBudgetSessionPath.parse("") : path;
        if (workspaceId == null) {
            throw invalid("workspaceId is required");
        }
        Instant now = Instant.now();
        UUID entryId = UUID.randomUUID();
        AtomicReference<McpBudgetTypes.Caps> capsRef = new AtomicReference<>();
        try {
            newTransaction.executeWithoutResult(status -> {
                McpBudgetTypes.Caps caps = resolver.resolve(serverName, workspaceId, sessionPath,
                        runId, now);
                resolver.checkDepth(caps, sessionPath, null);
                capsRef.set(caps);
                store.insertReserved(entryId, operationItemId, workspaceId, caps.serverName(),
                        principalId, runId, sessionPath.leaf(), sessionPath.text(), estimate, now);
                for (McpBudgetTypes.Layer layer : caps.layers()) {
                    store.ensureCounter(layer, caps.serverName(), caps.windowStart());
                    if (!store.reserveLayer(layer, caps.serverName(), caps.windowStart(),
                            estimate)) {
                        throw new CapExceeded(layer);
                    }
                }
            });
            return entryId;
        } catch (DuplicateKeyException duplicate) {
            return store.findReservation(operationItemId)
                    .map(McpBudgetTypes.Reservation::entryId)
                    .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                            "MCP_BUDGET_RESERVATION_CONFLICT",
                            "The operation item already has a reservation"));
        } catch (CapExceeded exceeded) {
            McpBudgetTypes.Caps caps = capsRef.get();
            if (caps == null) {
                throw new IllegalStateException("cap exceeded before caps were resolved", exceeded);
            }
            throw reject(operationItemId, workspaceId, caps.serverName(), principalId, runId,
                    sessionPath, estimate, caps, exceeded.layer());
        } catch (CpApiException exception) {
            if ("MCP_BUDGET_DEPTH_EXCEEDED".equals(exception.getCode())) {
                recordRejected(operationItemId, workspaceId, serverName, principalId, runId,
                        sessionPath.leaf(), sessionPath.text(), McpBudgetTypes.LEVEL_INSTANCE,
                        exception.getCode());
            }
            throw exception;
        }
    }

    public void settle(UUID operationItemId, McpBudgetTypes.Estimate actual) {
        if (actual == null) {
            throw invalid("actual cost is required");
        }
        if (operationItemId == null) {
            throw invalid("operationItemId is required");
        }
        McpBudgetTypes.Reservation reservation = requireReservation(operationItemId);
        if (store.hasPhase(operationItemId, McpBudgetTypes.PHASE_SETTLED)) {
            return;
        }
        if (store.hasPhase(operationItemId, McpBudgetTypes.PHASE_RELEASED)) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_BUDGET_ALREADY_RELEASED",
                    "The reservation was already released; it cannot be settled");
        }
        McpBudgetTypes.Caps caps = reservationCaps(reservation);
        if (actual.exceeds(reservation.estimate())) {
            logger.warn("[MCP_BUDGET] event=overshoot operationItemId={} server={} "
                            + "estCalls={} actualCalls={} estTokens={} actualTokens={} "
                            + "estBytes={} actualBytes={}",
                    operationItemId, reservation.serverName(),
                    reservation.estimate().calls(), actual.calls(),
                    reservation.estimate().tokens(), actual.tokens(),
                    reservation.estimate().bytes(), actual.bytes());
        }
        Instant now = Instant.now();
        try {
            List<McpBudgetTypes.Reading> readings = new ArrayList<>();
            newTransaction.executeWithoutResult(status -> {
                store.insertSettled(reservation, actual, "success", now);
                for (McpBudgetTypes.Layer layer : caps.layers()) {
                    store.settleLayer(layer, caps.serverName(), caps.windowStart(),
                            reservation.estimate(), actual);
                    readings.add(store.readLayer(layer, caps.serverName(), caps.windowStart()));
                }
                store.insertReleased(reservation, reservation.estimate(), "success", now);
            });
            softThreshold.afterSettle(caps, reservation, readings);
        } catch (DuplicateKeyException duplicate) {
            logger.info("[MCP_BUDGET] event=settle_idempotent operationItemId={}",
                    operationItemId);
        }
    }

    public void release(UUID operationItemId, String outcome) {
        if (operationItemId == null) {
            throw invalid("operationItemId is required");
        }
        if (!"failed".equals(outcome) && !"timeout".equals(outcome)) {
            throw invalid("release outcome must be failed or timeout");
        }
        McpBudgetTypes.Reservation reservation = requireReservation(operationItemId);
        if (store.hasPhase(operationItemId, McpBudgetTypes.PHASE_RELEASED)) {
            return;
        }
        if (store.hasPhase(operationItemId, McpBudgetTypes.PHASE_SETTLED)) {
            return;
        }
        McpBudgetTypes.Caps caps = reservationCaps(reservation);
        Instant now = Instant.now();
        try {
            newTransaction.executeWithoutResult(status -> {
                store.insertReleased(reservation, reservation.estimate(), outcome, now);
                for (McpBudgetTypes.Layer layer : caps.layers()) {
                    store.releaseLayer(layer, caps.serverName(), caps.windowStart(),
                            reservation.estimate());
                }
            });
        } catch (DuplicateKeyException duplicate) {
            logger.info("[MCP_BUDGET] event=release_idempotent operationItemId={}",
                    operationItemId);
        }
    }

    /** Read face for the UI and the 429 body: used / cap / remaining for every path node. */
    public List<McpBudgetTypes.Reading> snapshot(UUID workspaceId, String serverName, UUID runId,
                                                 McpBudgetSessionPath path) {
        McpBudgetTypes.Caps caps = resolver.resolve(serverName, workspaceId, path, runId,
                Instant.now());
        return caps.layers().stream()
                .map(layer -> store.readLayer(layer, caps.serverName(), caps.windowStart()))
                .toList();
    }

    /**
     * task-1866: the HTTP snapshot face. It reads the stored child value and the clamped effective
     * value from the same resolver, then joins the existing counter projection for used/remaining;
     * there is no second accounting table.
     */
    public McpBudgetTypes.Snapshot detailedSnapshot(UUID workspaceId, String serverName, UUID runId,
                                                    McpBudgetSessionPath path) {
        McpBudgetTypes.DetailedCaps caps = resolver.resolveDetailed(serverName, workspaceId, path,
                runId, Instant.now());
        List<McpBudgetTypes.SnapshotLayer> layers = new ArrayList<>();
        for (McpBudgetTypes.DetailedLayer layer : caps.layers()) {
            McpBudgetTypes.Reading reading = store.readLayer(
                    new McpBudgetTypes.Layer(layer.kind(), layer.counterScopeId(),
                            layer.scopeId(), layer.effectiveCalls(), null,
                            layer.effectiveBytes(), layer.effectiveSoftPct()),
                    caps.serverName(), caps.windowStart());
            layers.add(new McpBudgetTypes.SnapshotLayer(layer.kind(), layer.scopeId(),
                    caps.serverName(),
                    metric(reading.usedCalls(), layer.configuredCalls(), layer.effectiveCalls(),
                            layer.sourceCalls()),
                    metric(reading.usedBytes(), layer.configuredBytes(), layer.effectiveBytes(),
                            layer.sourceBytes()),
                    layer.effectiveSoftPct(),
                    softTriggered(reading.usedCalls(), layer.effectiveCalls(),
                            layer.effectiveSoftPct())
                            || softTriggered(reading.usedBytes(), layer.effectiveBytes(),
                            layer.effectiveSoftPct()),
                    caps.period(), caps.windowStart(), caps.depthLimit(), caps.runFanoutLimit()));
        }
        return new McpBudgetTypes.Snapshot(caps.serverName(), caps.period(), caps.windowStart(),
                caps.depthLimit(), caps.runFanoutLimit(), layers);
    }

    /**
     * task-1866: the instance layer has no workspace anchor. It is still one row of the same
     * budget pool: the instance limit supplies configured/effective, and the window counter supplies
     * used/remaining. No workspace, session or run layer is invented.
     */
    public McpBudgetTypes.Snapshot instanceSnapshot(String serverName) {
        String server = serverName == null ? "" : serverName.trim();
        if (server.isEmpty()) {
            throw invalid("serverName is required");
        }
        McpBudgetTypes.InstanceLimit limit = resolver.instanceLimit(server);
        Instant windowStart = McpBudgetCapResolver.windowStart(Instant.now(), limit.period());
        McpBudgetTypes.Layer layer = new McpBudgetTypes.Layer(
                McpBudgetTypes.LEVEL_INSTANCE,
                McpBudgetCapResolver.instanceScopeId(server),
                server, limit.maxCalls(), null, limit.maxBytes(), limit.softPct());
        McpBudgetTypes.Reading reading = store.readLayer(layer, server, windowStart);
        McpBudgetTypes.SnapshotLayer snapshotLayer = new McpBudgetTypes.SnapshotLayer(
                McpBudgetTypes.LEVEL_INSTANCE, server, server,
                metric(reading.usedCalls(), limit.maxCalls(), limit.maxCalls(),
                        McpBudgetTypes.LEVEL_INSTANCE),
                metric(reading.usedBytes(), limit.maxBytes(), limit.maxBytes(),
                        McpBudgetTypes.LEVEL_INSTANCE),
                limit.softPct(),
                softTriggered(reading.usedCalls(), limit.maxCalls(), limit.softPct())
                        || softTriggered(reading.usedBytes(), limit.maxBytes(), limit.softPct()),
                limit.period(), windowStart, limit.depthLimit(), limit.runFanoutLimit());
        return new McpBudgetTypes.Snapshot(server, limit.period(), windowStart,
                limit.depthLimit(), limit.runFanoutLimit(), List.of(snapshotLayer));
    }

    private static McpBudgetTypes.Metric metric(long used, Long configured, Long effective,
                                                String source) {
        return new McpBudgetTypes.Metric(used, configured, effective,
                effective == null ? null : effective - used, source);
    }

    private static boolean softTriggered(long used, Long cap, int softPct) {
        return cap != null && cap > 0 && used > 0 && used * 100L >= cap * softPct;
    }

    private McpBudgetTypes.Caps reservationCaps(McpBudgetTypes.Reservation reservation) {
        return resolver.resolve(reservation.serverName(), reservation.workspaceId(),
                McpBudgetSessionPath.parse(reservation.sessionPath()), reservation.runId(),
                reservation.createdAt());
    }

    private McpBudgetTypes.Reservation requireReservation(UUID operationItemId) {
        return store.findReservation(operationItemId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "MCP_BUDGET_RESERVATION_NOT_FOUND",
                        "No reserved budget entry for this operation item"));
    }

    private CpApiException reject(UUID operationItemId, UUID workspaceId, String serverName,
                                  UUID principalId, UUID runId, McpBudgetSessionPath path,
                                  McpBudgetTypes.Estimate estimate, McpBudgetTypes.Caps caps,
                                  McpBudgetTypes.Layer level) {
        recordRejected(operationItemId, workspaceId, serverName, principalId, runId,
                path.leaf(), path.text(), level.kind(), "MCP_BUDGET_CAP_EXCEEDED");
        McpBudgetTypes.Reading reading = store.readLayer(level, serverName, caps.windowStart());
        Map<String, Object> extra = capExceededExtra(caps, level, reading, estimate);
        String detail = "MCP budget is exhausted at the " + level.kind() + " level for server '"
                + serverName + "': " + extra.get("metric") + " used " + extra.get("used")
                + " of " + extra.get("cap") + " (remaining " + extra.get("remaining")
                + "). Wait for the next budget window or ask an administrator to raise this cap.";
        return new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "MCP_BUDGET_CAP_EXCEEDED", detail)
                .withExtra(extra);
    }

    public void recordRejected(UUID operationItemId, UUID workspaceId, String serverName,
                               UUID principalId, UUID runId, UUID sessionId, String sessionPath,
                               String capLevel, String code) {
        newTransaction.executeWithoutResult(status -> {
            if (store.insertRejected(operationItemId, workspaceId, serverName, principalId, runId,
                    sessionId, sessionPath, capLevel, Instant.now())) {
                audit.recordDurableChange(store.existingAuditUser(principalId),
                        store.existingAuditWorkspace(workspaceId), "mcp_budget_rejected",
                        "mcp_budget", operationItemId.toString(),
                        "code=" + AuditLogger.escapeField(code) + ";level="
                                + AuditLogger.escapeField(capLevel) + ";serverName="
                                + AuditLogger.escapeField(serverName));
            }
        });
    }

    private static Map<String, Object> capExceededExtra(McpBudgetTypes.Caps caps,
                                                        McpBudgetTypes.Layer level,
                                                        McpBudgetTypes.Reading reading,
                                                        McpBudgetTypes.Estimate estimate) {
        String metric = "calls";
        long used = reading.usedCalls();
        long cap = level.capCalls() == null ? 0L : level.capCalls();
        if (over(reading.usedCalls(), level.capCalls(), estimate.calls())) {
            metric = "calls";
        } else if (over(reading.usedTokens(), level.capTokens(), estimate.tokens())) {
            metric = "tokens";
            used = reading.usedTokens();
            cap = level.capTokens() == null ? 0L : level.capTokens();
        } else if (over(reading.usedBytes(), level.capBytes(), estimate.bytes())) {
            metric = "bytes";
            used = reading.usedBytes();
            cap = level.capBytes() == null ? 0L : level.capBytes();
        } else if (level.capCalls() != null) {
            used = reading.usedCalls();
            cap = level.capCalls();
        } else if (level.capTokens() != null) {
            metric = "tokens";
            used = reading.usedTokens();
            cap = level.capTokens();
        } else if (level.capBytes() != null) {
            metric = "bytes";
            used = reading.usedBytes();
            cap = level.capBytes();
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("serverName", caps.serverName());
        extra.put("level", level.kind());
        extra.put("scopeId", level.scopeId());
        extra.put("metric", metric);
        extra.put("used", used);
        extra.put("cap", cap);
        extra.put("remaining", cap - used);
        extra.put("windowStart", caps.windowStart().toString());
        extra.put("estimate", estimateMap(estimate));
        extra.put("usage", usageMap(reading, level));
        return extra;
    }

    private static boolean over(long used, Long cap, long delta) {
        return cap != null && used + delta > cap;
    }

    private static Map<String, Object> estimateMap(McpBudgetTypes.Estimate estimate) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("calls", estimate.calls());
        map.put("tokens", estimate.tokens());
        map.put("bytes", estimate.bytes());
        return map;
    }

    private static Map<String, Object> usageMap(McpBudgetTypes.Reading reading,
                                                McpBudgetTypes.Layer level) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("calls", metricMap(reading.usedCalls(), level.capCalls()));
        usage.put("tokens", metricMap(reading.usedTokens(), level.capTokens()));
        usage.put("bytes", metricMap(reading.usedBytes(), level.capBytes()));
        return usage;
    }

    private static Map<String, Object> metricMap(long used, Long cap) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("used", used);
        map.put("cap", cap);
        map.put("remaining", cap == null ? null : cap - used);
        return map;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    /** Internal control flow: unwinds the reservation transaction without an HTTP mapping. */
    private static final class CapExceeded extends RuntimeException {

        private final McpBudgetTypes.Layer layer;

        private CapExceeded(McpBudgetTypes.Layer layer) {
            super("budget cap exceeded at " + layer.kind(), null, false, false);
            this.layer = layer;
        }

        private McpBudgetTypes.Layer layer() {
            return layer;
        }
    }
}
