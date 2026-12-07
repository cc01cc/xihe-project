package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.context.entity.ContextSourceHash;
import com.cc01cc.p.xihe.cp.context.repository.ContextSourceHashRepository;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient.SourceRead;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient.SourceReadKind;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * PLAN-0340: per-run context source refresh with L1-slot replacement events.
 *
 * <p>task-2090 makes every source, hash and cache entry root-scoped. The Run's frozen working root
 * is resolved once by {@link WorkingRootContextResolver}; continuation never re-reads Workspace or
 * Session defaults. Nested instructions are separate, tool-triggered additions on the Agent ledger.
 */
@Service
public class ContextSourceRefreshService {

    private static final Logger logger = LoggerFactory.getLogger(ContextSourceRefreshService.class);

    public static final String SOURCE_KEY = "AGENTS.md";
    public static final String SOURCE_PATH = "AGENTS.md";

    public static final String STATUS_CREATED = "created";
    public static final String STATUS_UPDATED = "updated";
    public static final String STATUS_UNCHANGED = "unchanged";
    public static final String STATUS_FAILED = "failed";

    public static final String L1_OK = "ok";
    public static final String L1_MISSING = "missing";
    public static final String L1_UNAVAILABLE = "unavailable";
    public static final String L1_FAILED = "failed";
    public static final String L1_UNKNOWN = "unknown";

    public static final String ENV_OK = "ok";
    public static final String ENV_NOT_REPOSITORY = "not_repository";
    public static final String ENV_UNAVAILABLE = "unavailable";
    public static final String ENV_UNKNOWN = "unknown";

    public static final int DEFAULT_AGENTS_MD_MAX_BYTES = 32_768;
    public static final int DEFAULT_ENV_MAX_BYTES = 4_096;

    private final ContextService contextService;
    private final ContextSourceHashRepository sourceHashRepository;
    private final RuntimeContextSourceClient runtimeContextSourceClient;
    private final ContextProjectionService projectionService;
    private final ObjectMapper objectMapper;
    private final WorkingRootContextResolver workingRoots;

    public ContextSourceRefreshService(ContextService contextService,
                                       ContextSourceHashRepository sourceHashRepository,
                                       RuntimeContextSourceClient runtimeContextSourceClient,
                                       ContextProjectionService projectionService,
                                       ObjectMapper objectMapper,
                                       WorkingRootContextResolver workingRoots) {
        this.contextService = contextService;
        this.sourceHashRepository = sourceHashRepository;
        this.runtimeContextSourceClient = runtimeContextSourceClient;
        this.projectionService = projectionService;
        this.objectMapper = objectMapper;
        this.workingRoots = workingRoots;
    }

    @Transactional
    public String refreshForRun(String sessionId, String workspaceId, String userId) {
        return refreshForRun(sessionId, workspaceId, userId, true);
    }

    @Transactional
    public String refreshForRun(String sessionId, String workspaceId, String userId,
                                boolean refreshRootAgentsMd) {
        WorkingRootContextResolver.Binding binding = workingRoots.currentRun(sessionId, workspaceId);
        return refreshForRoot(sessionId, workspaceId, userId, binding.rootId(), refreshRootAgentsMd);
    }

    /** Production and test seam for one already-validated frozen root. */
    @Transactional
    public String refreshForRoot(String sessionId, String workspaceId, String userId,
                                 String rootId, boolean refreshRootAgentsMd) {
        String result = refreshRootAgentsMd
                ? refreshRootAgents(sessionId, workspaceId, userId, rootId)
                : STATUS_UNCHANGED;
        refreshEnvFacts(sessionId, workspaceId, userId, rootId, rootId);
        return result;
    }

    /** Manual refresh path: still resolves the current Run snapshot; never a default root. */
    @Transactional
    public String refresh(String sessionId, String workspaceId, String userId) {
        return refreshForRun(sessionId, workspaceId, userId, true);
    }

    @Transactional(readOnly = true)
    public boolean hasSuccessfulSessionL1Snapshot(String sessionId) {
        String runId = org.slf4j.MDC.get("chatRunId");
        if (runId == null || runId.isBlank()) {
            return false;
        }
        try {
            var run = workingRoots.requireRun(runId, sessionId, null);
            String rootId = run.getWorkingRoot().getRootId() == null
                    ? null : run.getWorkingRoot().getRootId().toString();
            return hasSuccessfulSessionL1Snapshot(sessionId, rootId);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Transactional(readOnly = true)
    public boolean hasSuccessfulSessionL1Snapshot(String sessionId, String rootId) {
        String status = projectedL1Status(sessionId);
        String projectedRoot = projectedL1RootId(sessionId);
        if (status == null && lastSessionL1Hash(sessionId, rootId) != null) {
            return Objects.equals(projectedRoot, rootId);
        }
        return Objects.equals(projectedRoot, rootId)
                && (L1_OK.equals(status) || L1_MISSING.equals(status));
    }

    private String refreshRootAgents(String sessionId, String workspaceId, String userId,
                                     String rootId) {
        SourceRead read;
        try {
            read = runtimeContextSourceClient.readAgents(workspaceId, rootId);
        } catch (Exception e) {
            logger.warn(LogRedactor.redact(
                    "Runtime source fetch failed workspaceId=" + workspaceId
                            + " rootId=" + rootId + " err=" + e.getMessage()));
            read = SourceRead.error(null);
        }

        if (read.kind() == SourceReadKind.ABSENT) {
            return emitMissing(sessionId, workspaceId, userId, rootId);
        }
        if (read.kind() == SourceReadKind.ERROR) {
            String failureStatus = read.failureStatus();
            emitSourceState(sessionId, workspaceId, userId, rootId, failureStatus);
            return failureStatus;
        }
        return ingestContent(sessionId, workspaceId, userId, rootId, read.content());
    }

    private String ingestContent(String sessionId, String workspaceId, String userId,
                                 String rootId, String content) {
        String text = content == null ? "" : content;
        boolean truncated = false;
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length > DEFAULT_AGENTS_MD_MAX_BYTES) {
            text = cutUtf8(text, DEFAULT_AGENTS_MD_MAX_BYTES);
            truncated = true;
        }
        String hash = sha256(text.getBytes(StandardCharsets.UTF_8));

        String lastInjected = lastSessionL1Hash(sessionId, rootId);
        boolean firstOrChanged = lastInjected == null || !lastInjected.equals(hash);

        String scopedKey = rootCacheKey(rootId);
        Optional<ContextSourceHash> existing = sourceHashRepository
                .findByWorkspaceIdAndSourceKey(workspaceId, scopedKey);
        String prevRootHash = existing.map(ContextSourceHash::getHash).orElse(null);
        boolean created = prevRootHash == null;

        // The old workspace-scoped row is rebuildable and can never represent all roots.
        sourceHashRepository.deleteByWorkspaceIdAndSourceKey(workspaceId, SOURCE_KEY);

        if (!firstOrChanged) {
            upsertRootHash(workspaceId, scopedKey, hash, existing.orElse(null));
            return STATUS_UNCHANGED;
        }

        String rendered = text.isBlank()
                ? ""
                : ContextInjectionRender.renderAgentsChain(List.of(
                        new ContextInjectionRender.SourceEntry(SOURCE_PATH, text)));
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("status", created ? STATUS_CREATED : STATUS_UPDATED);
        payload.put("l1_status", L1_OK);
        payload.put("source_hash", hash);
        payload.put("baseline_hash", hash);
        payload.put("rendered_text", rendered);
        payload.put("root_id", rootId);
        payload.put("working_root_id", rootId);
        ArrayNode sources = payload.putArray("sources");
        ObjectNode src = sources.addObject();
        src.put("key", SOURCE_KEY);
        src.put("path", SOURCE_PATH);
        src.put("root_id", rootId);
        src.put("source_type", "agents_md");
        src.put("content", text);
        src.put("content_hash", hash);
        src.put("truncated", truncated);
        src.put("bytes", raw.length);
        src.put("state", L1_OK);

        contextService.appendEvent(sessionId, workspaceId, userId, "context.source_changed",
                objectMapper.convertValue(payload, Map.class));
        upsertRootHash(workspaceId, scopedKey, hash, existing.orElse(null));
        logger.info(LogRedactor.redact(
                "context sources refreshed sessionId=" + sessionId + " rootId=" + rootId
                        + " status=" + payload.get("status").asText()
                        + " hashPrefix=" + hash.substring(0, Math.min(8, hash.length()))));
        return payload.get("status").asText();
    }

    private String emitMissing(String sessionId, String workspaceId, String userId, String rootId) {
        if (L1_MISSING.equals(projectedL1Status(sessionId))
                && Objects.equals(projectedL1RootId(sessionId), rootId)
                && lastSessionL1Hash(sessionId, rootId) == null) {
            return L1_MISSING;
        }
        emitSourceState(sessionId, workspaceId, userId, rootId, L1_MISSING);
        return L1_MISSING;
    }

    private void emitSourceState(String sessionId, String workspaceId, String userId,
                                 String rootId, String l1Status) {
        if (l1Status.equals(projectedL1Status(sessionId))
                && Objects.equals(projectedL1RootId(sessionId), rootId)
                && lastSessionL1Hash(sessionId, rootId) == null) {
            return;
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("status", l1Status);
        payload.put("l1_status", l1Status);
        payload.put("source_hash", "");
        payload.put("rendered_text", "");
        payload.put("root_id", rootId);
        payload.put("working_root_id", rootId);
        payload.putArray("sources");
        contextService.appendEvent(sessionId, workspaceId, userId, "context.source_changed",
                objectMapper.convertValue(payload, Map.class));
        logger.info(LogRedactor.redact(
                "context source state sessionId=" + sessionId + " rootId=" + rootId
                        + " l1_status=" + l1Status));
    }

    @Transactional
    public void markSourceUnavailable(String sessionId, String workspaceId, String userId) {
        WorkingRootContextResolver.Binding binding = workingRoots.currentRun(sessionId, workspaceId);
        markSourceUnavailable(sessionId, workspaceId, userId, binding.rootId());
    }

    @Transactional
    public void markSourceUnavailable(String sessionId, String workspaceId, String userId,
                                      String rootId) {
        try {
            emitSourceState(sessionId, workspaceId, userId, rootId, L1_UNAVAILABLE);
        } catch (Exception e) {
            logger.warn(LogRedactor.redact(
                    "emit source unavailable failed sessionId=" + sessionId
                            + " rootId=" + rootId + " err=" + e.getMessage()));
        }
    }

    /**
     * First touch of another permission root records that root's env/Git facts without changing the
     * Run's frozen working-root projection.
     */
    @Transactional
    public void observeRootFacts(String sessionId, String workspaceId, String userId,
                                 String rootId, String workingRootId) {
        refreshEnvFacts(sessionId, workspaceId, userId, rootId, workingRootId);
    }

    private void refreshEnvFacts(String sessionId, String workspaceId, String userId,
                                 String rootId, String workingRootId) {
        Optional<Map<String, Object>> factsOpt;
        try {
            factsOpt = runtimeContextSourceClient.readGitFacts(workspaceId, rootId);
        } catch (RuntimeException unavailable) {
            factsOpt = Optional.empty();
        }
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = context.get("epoch") instanceof ObjectNode node ? node : null;
        Map<String, Object> previousRoots = previousEnvRoots(epoch);
        Map<String, Object> previous = asMap(previousRoots.get(rootId));

        Map<String, Object> next = factsOpt.isEmpty()
                ? unavailableFacts(rootId, previous)
                : factsFromRuntime(rootId, factsOpt.get());

        Map<String, Object> comparableNext = comparableRoot(next);
        Map<String, Object> comparablePrevious = comparableRoot(previous);
        if (Objects.equals(comparableNext, comparablePrevious)) {
            return;
        }

        Map<String, Object> merged = new TreeMap<>(previousRoots);
        merged.put(rootId, next);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("root_id", rootId);
        payload.put("working_root_id", workingRootId);
        payload.set("env_roots", objectMapper.valueToTree(merged));
        payload.put("root_env_status", String.valueOf(next.getOrDefault("status", ENV_UNKNOWN)));
        if (Objects.equals(rootId, workingRootId)) {
            payload.put("branch", String.valueOf(next.getOrDefault("branch", "")));
            payload.put("head", String.valueOf(next.getOrDefault("head", "")));
            payload.put("is_repository", Boolean.TRUE.equals(next.get("is_repository")));
            payload.put("env_status", String.valueOf(next.getOrDefault("status", ENV_UNKNOWN)));
            putNullable(payload, "env_cwd", textOrNull(next.get("cwd")));
            putNullable(payload, "env_platform", textOrNull(next.get("platform")));
            putNullable(payload, "env_shell", textOrNull(next.get("shell")));
            putNullable(payload, "env_observed_at", textOrNull(next.get("observed_at")));
        }
        contextService.appendEvent(sessionId, workspaceId, userId, "context.env_updated",
                objectMapper.convertValue(payload, Map.class));
    }

    private Map<String, Object> factsFromRuntime(String rootId, Map<String, Object> facts) {
        boolean repository = Boolean.TRUE.equals(facts.get("isRepository"));
        String branch = factText(facts, "branch");
        String head = factText(facts, "head");
        boolean upgraded = facts.containsKey("observedAt");
        String status;
        if (!upgraded) {
            status = ENV_UNKNOWN;
        } else if (repository) {
            status = branch.isBlank() || head.isBlank() ? ENV_UNKNOWN : ENV_OK;
        } else {
            status = ENV_NOT_REPOSITORY;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("root_id", rootId);
        root.put("status", status);
        root.put("is_repository", repository);
        root.put("branch", branch);
        root.put("head", head);
        root.put("cwd", upgraded ? factTextOrNull(facts, "cwd") : null);
        root.put("platform", upgraded ? factTextOrNull(facts, "platform") : null);
        root.put("shell", upgraded ? factTextOrNull(facts, "shell") : null);
        Object executableDirs = facts.get("executableDirs");
        root.put("executable_dirs", executableDirs instanceof List<?> list ? List.copyOf(list) : List.of());
        root.put("source", factTextOrNull(facts, "source"));
        root.put("observed_at", upgraded ? factTextOrNull(facts, "observedAt")
                : java.time.Instant.now().toString());
        return root;
    }

    private static Map<String, Object> unavailableFacts(String rootId, Map<String, Object> previous) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("root_id", rootId);
        root.put("status", ENV_UNAVAILABLE);
        root.put("is_repository", Boolean.TRUE.equals(previous.get("is_repository")));
        root.put("branch", textOrEmpty(previous.get("branch")));
        root.put("head", textOrEmpty(previous.get("head")));
        root.put("cwd", previous.get("cwd"));
        root.put("platform", previous.get("platform"));
        root.put("shell", previous.get("shell"));
        root.put("executable_dirs", previous.getOrDefault("executable_dirs", List.of()));
        root.put("source", "unavailable");
        root.put("observed_at", previous.get("observed_at"));
        return root;
    }

    private static Map<String, Object> comparableRoot(Map<String, Object> root) {
        Map<String, Object> comparable = new LinkedHashMap<>(root);
        comparable.remove("observed_at");
        return comparable;
    }

    private Map<String, Object> previousEnvRoots(ObjectNode epoch) {
        Map<String, Object> roots = new TreeMap<>();
        if (epoch == null || !epoch.path("env_roots").isObject()) {
            return roots;
        }
        epoch.path("env_roots").properties().forEach(entry ->
                roots.put(entry.getKey(), objectMapper.convertValue(entry.getValue(), Map.class)));
        return roots;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String factText(Map<String, Object> facts, String key) {
        Object value = facts.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static String factTextOrNull(Map<String, Object> facts, String key) {
        Object value = facts.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static String textOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String textOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static void putNullable(ObjectNode payload, String field, String value) {
        if (value == null) {
            payload.putNull(field);
        } else {
            payload.put(field, value);
        }
    }

    private String projectedL1Status(String sessionId) {
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = context.get("epoch") instanceof ObjectNode node ? node : null;
        if (epoch == null || !epoch.hasNonNull("l1_status")) {
            return null;
        }
        String status = epoch.get("l1_status").asText();
        return status.isBlank() ? null : status;
    }

    private String projectedL1RootId(String sessionId) {
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = context.get("epoch") instanceof ObjectNode node ? node : null;
        if (epoch == null || !epoch.hasNonNull("l1_root_id")) {
            return null;
        }
        String rootId = epoch.get("l1_root_id").asText();
        return rootId.isBlank() ? null : rootId;
    }

    private void upsertRootHash(String workspaceId, String scopedKey, String hash,
                                ContextSourceHash existing) {
        ContextSourceHash row = existing != null
                ? existing : new ContextSourceHash(workspaceId, scopedKey, hash);
        row.setHash(hash);
        sourceHashRepository.save(row);
    }

    private String lastSessionL1Hash(String sessionId, String rootId) {
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = context.get("epoch") instanceof ObjectNode node ? node : null;
        if (epoch == null || !Objects.equals(projectedRoot(epoch), rootId)) {
            return null;
        }
        if (!epoch.hasNonNull("source_hash")) {
            return null;
        }
        String hash = epoch.get("source_hash").asText();
        return hash.isBlank() ? null : hash;
    }

    private static String projectedRoot(ObjectNode epoch) {
        return epoch.hasNonNull("l1_root_id") ? epoch.get("l1_root_id").asText() : null;
    }

    public static String rootCacheKey(String rootId) {
        return rootId + ":" + SOURCE_KEY;
    }

    static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encoded = digest.digest(content);
            return Base64.getEncoder().encodeToString(encoded);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String cutUtf8(String text, int maxBytes) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int limit = Math.min(maxBytes, raw.length);
        while (limit > 0 && limit < raw.length && (raw[limit] & 0xC0) == 0x80) {
            limit--;
        }
        return new String(raw, 0, limit, StandardCharsets.UTF_8);
    }
}
