package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.mcp.entity.McpServer;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class McpToolTimeoutService {
    private static final Logger logger = LoggerFactory.getLogger(McpToolTimeoutService.class);
    static final long DEFAULT_CACHE_TTL_SECONDS = 300L;
    @Value("${cp.mcp.toolmap.ttl-seconds:300}")
    private long cacheTtlSeconds = DEFAULT_CACHE_TTL_SECONDS;
    private final McpServerRepository mcpServers;
    private final ConfigService configService;
    private final ToolTimeoutPolicy toolTimeoutPolicy;
    private final Map<String, Map<String, String>> toolServerCache = new ConcurrentHashMap<>();
    private final Map<String, Instant> cacheTimestamps = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> mappingEpochs = new ConcurrentHashMap<>();
    private final Map<String, Long> rebuiltEpochs = new ConcurrentHashMap<>();
    private final Set<String> warnedRemoteTimeouts = ConcurrentHashMap.newKeySet();
    public McpToolTimeoutService(McpServerRepository mcpServers,
                                 ConfigService configService,
                                 ToolTimeoutPolicy toolTimeoutPolicy) {
        this.mcpServers = mcpServers;
        this.configService = configService;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
    }
    public Map<String, String> mappingFor(String wsId) {
        refreshCacheIfNeeded(wsId);
        return toolServerCache.getOrDefault(wsId, Collections.emptyMap());
    }
    public Map<String, String> mappingForUpdate(String wsId) {
        return toolServerCache.computeIfAbsent(wsId, k -> new ConcurrentHashMap<>());
    }
    public void putMapping(String wsId, Map<String, String> mapping) {
        toolServerCache.put(wsId, mapping);
        cacheTimestamps.put(wsId, Instant.now());
        mappingEpochs.computeIfAbsent(wsId, key -> new AtomicLong()).incrementAndGet();
    }
    public long mappingEpoch(String wsId) {
        AtomicLong epoch = mappingEpochs.get(wsId);
        return epoch == null ? 0L : epoch.get();
    }
    public boolean rebuiltForCurrentEpoch(String wsId) {
        Long rebuilt = rebuiltEpochs.get(wsId);
        return rebuilt != null && rebuilt == mappingEpoch(wsId);
    }
    public void markRebuiltForCurrentEpoch(String wsId) {
        rebuiltEpochs.put(wsId, mappingEpoch(wsId));
    }
    public Integer resolveConfigTimeoutSeconds(String wsId, String serverId, String userId) {
        if (serverId != null && !"__system__".equals(serverId)) {
            Optional<McpServer> server = remoteServer(wsId, serverId);
            if (server.isPresent()) {
                Integer configured = server.get().getToolTimeoutS();
                if (configured != null && configured > 0) {
                    if (configured <= ToolTimeoutPolicy.MAX_BUDGET_SECONDS) {
                        return configured;
                    }
                    if (warnedRemoteTimeouts.add(serverId + "=" + configured)) {
                        logger.warn(
                                "Remote MCP server {} tool_timeout_s={} exceeds MAX_BUDGET_SECONDS={}; falling back to system tool budget",
                                serverId, configured, ToolTimeoutPolicy.MAX_BUDGET_SECONDS);
                    }
                }
            }
        }
        return resolveSystemTimeoutSeconds(wsId, userId);
    }
    private Integer resolveSystemTimeoutSeconds(String wsId, String userId) {
        try {
            String raw = configService.resolve(
                    ToolTimeoutPolicy.SYSTEM_TOOL_DOMAIN,
                    ToolTimeoutPolicy.SYSTEM_TOOL_KEY,
                    uuidOrNull(userId),
                    uuidOrNull(wsId));
            return toolTimeoutPolicy.parseConfigSeconds(raw);
        } catch (Exception e) {
            logger.warn("system tool timeout config unavailable: {}", e.getMessage());
            return null;
        }
    }
    public Map<String, Object> toolTimeoutPayload(
            String wsId, String userId, Map<String, Integer> perCallTimeouts) {
        Map<String, Integer> perCall = perCallTimeouts == null ? Map.of() : perCallTimeouts;
        refreshCacheIfNeeded(wsId);
        Map<String, String> mapping = toolServerCache.getOrDefault(wsId, Collections.emptyMap());
        Map<String, Long> waits = new LinkedHashMap<>();
        Map<String, String> origins = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            Integer perCallSeconds = perCall.get(entry.getKey());
            Integer configSeconds = resolveConfigTimeoutSeconds(wsId, entry.getValue(), userId);
            if (perCallSeconds == null && configSeconds == null) {
                continue;
            }
            ToolTimeoutPolicy.ToolWaits resolved = toolTimeoutPolicy.resolve(perCallSeconds, configSeconds);
            waits.put(entry.getKey(), resolved.agentSeconds());
            origins.put(entry.getKey(), resolved.origin());
        }
        for (Map.Entry<String, Integer> entry : perCall.entrySet()) {
            if (waits.containsKey(entry.getKey())) {
                continue;
            }
            ToolTimeoutPolicy.ToolWaits resolved = toolTimeoutPolicy.resolve(entry.getValue(), null);
            waits.put(entry.getKey(), resolved.agentSeconds());
            origins.put(entry.getKey(), resolved.origin());
        }
        Integer systemSeconds = resolveConfigTimeoutSeconds(wsId, "__system__", userId);
        long systemWait = toolTimeoutPolicy.resolve(null, systemSeconds).agentSeconds();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("toolWaits", waits);
        payload.put("toolWaitOrigins", origins);
        payload.put("systemToolWait", systemWait);
        if (!perCall.isEmpty()) {
            payload.put("toolTimeouts", new LinkedHashMap<>(perCall));
        }
        payload.put("budgetCoverage", mapping.isEmpty() ? "partial" : "full");
        logger.info(
                "[LIFECYCLE] service=cp event=tool_timeout_payload wsId={} tools={} perCall={} systemWait={}s coverage={}",
                wsId, waits.size(), perCall.size(), systemWait, payload.get("budgetCoverage"));
        return payload;
    }
    private Optional<McpServer> remoteServer(String wsId, String serverId) {
        try {
            return mcpServers.findById(UUID.fromString(serverId))
                    .filter(server -> wsId.equals(server.getWorkspaceId()) && server.isEnabled());
        } catch (Exception e) {
            logger.warn("Remote server lookup failed, falling back to stdio: {}", e.getMessage());
            return Optional.empty();
        }
    }
    private static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private void refreshCacheIfNeeded(String wsId) {
        Instant lastRefresh = cacheTimestamps.get(wsId);
        Duration ttl = Duration.ofSeconds(cacheTtlSeconds);
        if (lastRefresh == null || Duration.between(lastRefresh, Instant.now()).compareTo(ttl) > 0) {
            toolServerCache.remove(wsId);
            toolServerCache.put(wsId, new ConcurrentHashMap<>());
            cacheTimestamps.put(wsId, Instant.now());
            mappingEpochs.computeIfAbsent(wsId, key -> new AtomicLong()).incrementAndGet();
        }
    }
}
