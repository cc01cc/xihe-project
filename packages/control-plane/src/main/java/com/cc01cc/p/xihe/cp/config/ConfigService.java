package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PLAN-0307: three-tier config resolution (workspace > user > instance) with
 * layer encapsulation (decision #19). Execution modules only ever consume the
 * merged effective view; layer concepts stay inside CP and the UI.
 */
@Service
public class ConfigService {

    @Autowired
    private org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService> apiRequestTemplates;

    private static final Logger log = LoggerFactory.getLogger(ConfigService.class);

    /**
     * Config domain target set (decision #13/#17/#37, extended by PLAN-0337 and PLAN-0373):
     * {@code approval-policy} carries the workspace-level approval mode (workspace-writable only —
     * the user layer must not expose a third place to set the approval mode, and instance-level
     * lockdown is expressed by locked deny/ask rules instead); {@code job-policy} (PLAN-0373) is
     * the job runtime-limit domain — instance default + hard cap, workspace can lower within the
     * cap, user layer never writable.
     */
    /** task-1411 批 B：并域后的两个合并域（`model-config`+`model-config`+`model-config`，`agent-config`+`agent-config`）。 */
    public static final String MODEL_CONFIG_DOMAIN = "model-config";
    public static final String AGENT_CONFIG_DOMAIN = "agent-config";

    /** `model-config` 里仍由 {@code ApiRequestTemplateService} 承接的三个键（task-1411：按 **key** 转发，不再按域）。 */
    public static final Set<String> TEMPLATE_KEYS =
        Set.of("templates", "connectionDefaultTemplates", "providerModelBindings");

    public static final Set<String> DOMAINS = Set.of(
        "model-config", "embedding", "rag",
        "agent-config", "agent-profile", "user-preference", "logging",
          "approval-policy", "context-templates", "pricing", "job-policy");

    /**
     * PLAN-0554: the 12 domains exposed by the settings UI. The legacy
     * {@code context-templates} and operations-only {@code pricing} domains
     * remain readable by their owners but are not part of the config-page
     * metadata contract.
     */
    public static final Set<String> UI_DOMAINS = Set.of(
        "model-config", "embedding", "rag", "agent-config",
        "agent-profile", "user-preference", "logging", "approval-policy", "job-policy");

    /**
     * 整块读写语义的显式层域：这些域按「一层一份整块文档」写入，走专属面板而不是通用行。
     *
     * <p><b>task-1411 批 A：来源算法已从「域」降到「键」（见 {@link #EXPLICIT_ONLY_KEYS}），
     * 这个集合不再决定来源。</b>它仍决定三件域级事实：整块写入的白名单扩展
     * （{@link #isLayerWritable}）、非管理员的实例层可读性（{@link #isReadableByNonAdmin}）
     * 与专属实例面板（{@link #INSTANCE_DEDICATED_DOMAINS}）。</p>
     */
    private static final Set<String> EXPLICIT_ONLY_DOMAINS = Set.of(
        "context-templates");

    /**
     * task-1411 批 A：**键级**显式集 —— 列在这里的键不跨层回落，其余键走
     * {@code 本层 → 上层 → code default} 的常规回落。
     *
     * <p>为什么必须降到键：锁定与环境覆盖本来就是 {@code (domain, key)} 粒度
     * （{@code ConfigLockService.find(domain,key)}、{@code candidateKeys(domain)}），
     * 只有来源算法是域粒度 —— 这才是「并域」的真阻塞：并域后同一个域里既要
     * 「模板整块显式」，又要「profile/模型参数逐级继承」，域粒度只能二选一。</p>
     *
     * <p>批 A 的读数（`ConfigServiceTest#meta_sourceIsKeyLevel`）：
     * 同一个 {@code model-config} 域里，{@code templates} 在 user 层没有行时来源是
     * {@code none}（显式，不回落），而 {@code connectionDefaultTemplates} 同一个域里来源是
     * {@code instance}（回落）。两个键、两种语义、一个域。</p>
     */
    private static final Map<String, Set<String>> EXPLICIT_ONLY_KEYS = Map.of(
        "context-templates", Set.of("templates", "defaultTemplate", "userDefault", "providerModelDefaults"));

    /** Whole-unit domains edited by dedicated panels, not the generic Instance rows. */
    private static final Set<String> INSTANCE_DEDICATED_DOMAINS = Set.of(
        "model-config", "embedding", "context-templates", "pricing");

    private static final Set<String> USER_WRITABLE_DOMAINS = Set.of(
        "model-config", "embedding", "rag",
          "agent-config", "agent-profile", "user-preference", "context-templates");

    /**
     * The workspace layer's writable set (5 domains after D-1122 49A / PLAN-0766 T2.4):
     * the four behavior domains plus {@code context-templates}, which predates the generic
     * config API and keeps its own dedicated template surface. The four model domains
     * (model-config, model-config, embedding, rag) left the workspace layer with T2.4 —
     * they stay writable at the instance and user layers, and readable merged-effective.
     */
    private static final Set<String> WORKSPACE_WRITABLE_DOMAINS = Set.of(
        "agent-config", "approval-policy", "context-templates", "job-policy");

    /**
     * D-928 / PLAN-0766 task-183: the workspace-default layer is the generic config API's
     * shared default layer, so its writable set is {@code WORKSPACE_WRITABLE ∩ UI_DOMAINS}
     * = the four behavior domains the generic read/meta face can serve (T2.4: the model
     * 4 domains left the workspace layer, so the intersection is 4, not 8). {@code context-templates}
     * is service-only (it has no meta view in the generic API) — accepting a write here
     * would persist a layer that no generic read surface can serve, the same hole
     * {@code model-config} already has (it stays instance-only). Those two
     * domains therefore answer 400 DOMAIN_NOT_WORKSPACE_WRITABLE on this layer.
     */
    private static final Set<String> WORKSPACE_DEFAULT_WRITABLE_DOMAINS =
        WORKSPACE_WRITABLE_DOMAINS.stream()
            .filter(UI_DOMAINS::contains)
            .collect(Collectors.toUnmodifiableSet());

    /**
     * task-344 / D-1213: {@code model-config} keys whose WHOLE-ROW clear stays forbidden, and
     * the one reason each one carries. Before task-344 the guard was keyed on the DOMAIN, so every key of
     * the domain answered 409 even though only published revisions are actually immutable — the same
     * "guard wider than the rule it protects" shape task-343 fixed on the write side. Every key NOT
     * listed here takes the generic clear path (audit row + idempotent 200), which is what the contract
     * for {@code DELETE /api/v1/config/{instance|workspace-default}/{domain}/{key}} already promises.
     * <p>Adding an entry is a deliberate act: a key belongs here only if clearing it would destroy
     * something that cannot be re-created through the dedicated writer.
     */
    private static final Map<String, String> BLOCKED_CLEAR_KEYS = Map.of(
        "templates",
        "published template revisions are immutable and a whole-row clear would erase their history");

    /** Decision #17: instructions is instance-level behaviour, never user/workspace writable. */
    private static final Map<String, Set<String>> INSTANCE_ONLY_KEYS = Map.of(
        "agent-config", Set.of("instructions",
            // PLAN-0492 决策 #19/#20: run budget hard ceilings are instance-level
            // only (0 = no ceiling); non-instance writes throw ConfigAccessException.
            "runMaxTurnsCeiling", "runMaxElapsedSecondsCeiling", "runMaxTokensCeiling",
            // PLAN-0493 决策 #12/#19: loop escalate/window ceilings are also
            // instance-only (tier-1 thresholds stay user/workspace tunable —
            // raising them only delays a gentle hint).
            "loopRepeatEscalateCeiling", "loopErrorRunEscalateCeiling",
            "loopStaleResultEscalateCeiling", "loopWindowSizeCeiling",
            // PLAN-0630 M1: the wake-chain depth is a platform-level threshold — it is resolved
            // with (userId=null, workspaceId=null) in WakeChainService.maxDepth(), so a user/
            // workspace value would be writable but never read (a silent no-op). Instance only.
            "wakeChainMaxDepth",
            // PLAN-0645 D45-01: the per-Session in-flight run cap is a resource-admission valve
            // resolved without user/workspace context (SessionRunConcurrencyGate), so it is
            // instance-only for the same reason wakeChainMaxDepth is.
            "maxConcurrentRunsPerSession",
            // PLAN-0630 M1: delegation budget ceilings (0 = no clamp), same shape as runMaxTurnsCeiling.
            "delegationMaxCountCeiling", "delegationMaxDepthCeiling"));

    /**
     * PLAN-0343 decision #11: pricing is the single cost authority and is an
     * instance-level operations concern (bill rates), not user/workspace tunable.
     */
    private static final Set<String> INSTANCE_ONLY_DOMAINS = Set.of("pricing");

    /** PLAN-0554: explicit-layer template domains keep their read-only builtin access. */
    public static boolean isExplicitOnlyDomain(String domain) {
        return EXPLICIT_ONLY_DOMAINS.contains(domain);
    }

    /**
     * task-1411 批 A：来源算法是**键级**的，不是域级的。
     *
     * <p>同一域里可以并存两种来源语义；{@link #meta} 的可见键集合与 provenance 都按这个判定。</p>
     */
    public static boolean isExplicitOnlyKey(String domain, String key) {
        return EXPLICIT_ONLY_KEYS.getOrDefault(domain, Set.of()).contains(key);
    }

    /**
     * task-1411 批 B：并域后 `model-config` 的**模板三键**仍允许写在 workspace/workspace-default 层
     * （D-1140：workspace 自有连接的按模型绑定写在自己那一层）。判据是 key 级 ——
     * 整个 `model-config` 仍是「模型域不进工作区层」（D-1122 T2.4）。
     */
    public static boolean isTemplateOnlyWrite(String domain, Map<String, String> entries) {
        return MODEL_CONFIG_DOMAIN.equals(domain) && !entries.isEmpty()
            && TEMPLATE_KEYS.containsAll(entries.keySet());
    }

    /** task-1411 批 B：只有 **per-workspace** 层接受模板键（D-1140）；workspace-default 仍整域拒绝。 */
    public static boolean allowsTemplateOnlyWrite(String layer, String domain, Map<String, String> entries) {
        return "workspace".equals(layer) && isTemplateOnlyWrite(domain, entries);
    }

    /** PLAN-0554: layer writability used by both meta and non-admin read filtering. */
    public static boolean isLayerWritable(String layer, String domain) {
        return switch (layer) {
            case "instance" -> true;
            case "user" -> USER_WRITABLE_DOMAINS.contains(domain) || isExplicitOnlyDomain(domain);
            case "workspace" -> WORKSPACE_WRITABLE_DOMAINS.contains(domain) || isExplicitOnlyDomain(domain);
            // D-928 / PLAN-0766 (task-183) + T2.4: exactly the four WORKSPACE_WRITABLE ∩
            // UI_DOMAINS behavior domains — no explicit-only extension (model-config
            // stays instance-only) and no service-only domain (context-templates has no
            // generic read face).
            case "workspace-default" -> WORKSPACE_DEFAULT_WRITABLE_DOMAINS.contains(domain);
            default -> false;
        };
    }

    /** PLAN-0554: instance-only keys must not be exposed in user/workspace views. */
    public static boolean isInstanceOnlyKey(String domain, String key) {
        return INSTANCE_ONLY_KEYS.getOrDefault(domain, Set.of()).contains(key);
    }

    /** PLAN-0554 R10: domains a non-admin can read at all (user/workspace writable). */
    public static boolean isReadableByNonAdmin(String domain) {
        return USER_WRITABLE_DOMAINS.contains(domain)
            || WORKSPACE_WRITABLE_DOMAINS.contains(domain)
            || isExplicitOnlyDomain(domain);
    }

    /**
     * task-167 (DSD-1519 R1): code defaults for the **merged read face only**.
     *
     * <p>Why not {@link #CODE_DEFAULTS}: that map is merged inside {@link #effective} and
     * {@link #resolve}, so every execution reader would see it —
     * {@code ChatController.resolveMaxInputTokens} would stop answering null, the Agent per-run
     * snapshot ({@code AGENT_RUN_OVERRIDE_DOMAINS}) would gain a defaults document, and
     * {@code DbPolicyContextProvider} would see {@code mode=manual} instead of nothing. This map is
     * read by {@link #resolveDomainWithReadFaceDefaults} and by {@link #meta} only, so
     * {@code effective()} / {@code resolve()} / {@code /internal/v1/config/effective} are untouched.</p>
     *
     * <p>Every value below is the fallback the execution code itself applies when the key is
     * absent (per-key evidence lives in
     * {@code internal/A03-xihe/evidence/2026-11-21-config-effective-defaults} and
     * {@code internal/A03-xihe/evidence/2026-11-28-context-policy-defaults}). Keys without
     * such a fallback stay absent on purpose: the read face must keep answering "no effective
     * value" rather than invent one.</p>
     */
    private static final Map<String, Map<String, String>> READ_FACE_DEFAULTS = Map.of(
        // PolicyEngine.java:278-280 / PolicyController.java:112 / ApprovalService.java:1144
        "approval-policy", Map.of(
            "mode", "manual"),
        // fingerprintEnabled: ContextFingerprintRecorder.java:171-192; maxInputTokens:
        // packages/agent/src/xihe_agent/context_policy.py:17 + context/compaction.py:142 (the Agent
        // owns this fallback, CP keeps its per-run override empty — the read face reports the value
        // a run actually uses); pruneWindowChars: context_policy.py:18 / LlmSummaryProvider.java:46;
        // recoveryBand: context_policy.py:19; summaryProvider: LlmSummaryProvider.java:287;
        // summaryTimeoutMs: LlmSummaryProvider.java:41; softThresholdPct / keepRecentMessages:
        // ContextService.java:738/265; agentsMdMaxBytes: ContextSourceRefreshService.java:70/163;
        // envMaxBytes: packages/agent/src/xihe_agent/agent_runner/langgraph_support.py:207.
        // hardThresholdPct / maxConsecutiveIneffective have no runtime consumer and summaryModel is
        // deployment-specific, so none of them is listed.
        "model-config", Map.of(
            "defaults", "{\"fingerprintEnabled\":true,\"maxInputTokens\":128000,"
                + "\"pruneWindowChars\":80000,\"recoveryBand\":0.8,"
                + "\"summaryProvider\":\"rule\",\"summaryTimeoutMs\":15000,"
                + "\"softThresholdPct\":0.70,\"keepRecentMessages\":10,"
                + "\"agentsMdMaxBytes\":32768,\"envMaxBytes\":4096}"),
        // UI facts: stores/settings.ts:91 (theme default "system"), i18n/locale.ts:11 (DEFAULT_LOCALE).
        "user-preference", Map.of(
            "theme", "system",
            "language", "zh-CN"));

    /**
     * Decision #24: resolved/effective include code defaults so the UI and the
     * execution modules agree on fallback values.
     */
    private static final Map<String, Map<String, String>> CODE_DEFAULTS = Map.of(
        "rag", Map.of(
            "chunkSize", "1000",
            "chunkOverlap", "200",
            "topK", "5",
            "minScore", "0.0"),
        "logging", Map.of(
            "logLevel", "INFO",
            "levelCp", "INFO",
            "levelAgent", "INFO",
            "levelRuntime", "INFO",
            // PLAN-0522: central telemetry relay is opt-in per instance; the
            // deployment still needs XIHE_TLM_URL/XIHE_TLM_INGEST_TOKEN.
            "centralTelemetryEnabled", "false"),
        // PLAN-0373 decision #8: job-policy code defaults — default 3600s (aligned
        // with the Runtime job fallback); max 0 = no cap configured (no clamping
        // until instance/env sets a positive ceiling).
        "job-policy", Map.of(
            "defaultTimeoutSecs", "3600",
            "maxTimeoutSecs", "0"),
            // PLAN-0492 decision #17/#19/#21 set the first token pair from the
            // 2026-10-13 calibration (p95=25535): 38303 = p95×1.5, 51070 = 2×p95.
            // task-99 (user ruling 2026-11-19) re-based ONLY the token pair: current
            // models (DeepSeek/Qwen) expose a 1M context, so a 40k-class run budget
            // stopped being a guardrail — task-91 measured ~6.8k tokens per LLM call,
            // i.e. 38303 was only ~5.6 calls and every 6-call workspace task died with
            // RUN_BUDGET_EXHAUSTED. 500000 ≈ 73 calls; the ceiling must sit above the
            // value (min(value, ceiling) would clamp 500000 back to 51070 and make the
            // change a no-op), so it moves 51070 -> 1000000 in the same batch. turns and
            // elapsed keep their PLAN-0492 values on purpose: only the token threshold
            // changed, not the counting rule (tool-schema trimming is a separate card).
        "agent-config", Map.ofEntries(
            Map.entry("runMaxTurns", "25"),
            Map.entry("runMaxElapsedSeconds", "600"),
            Map.entry("runMaxTokens", "500000"),
            Map.entry("runMaxTurnsCeiling", "100"),
            Map.entry("runMaxElapsedSecondsCeiling", "3600"),
            Map.entry("runMaxTokensCeiling", "1000000"),
            // task-101 (B): budget accounting mode. growth charges (input - cache_read)
            // + output per call so a cached prefix is not re-charged; cumulative keeps
            // the pre-B rule and exists as the rollback switch. Default growth because a
            // provider that reports no cache counter is charged in full (fail-open), i.e.
            // the worst case is byte-identical to cumulative.
            Map.entry("budgetAccounting", "growth"),
            // PLAN-0493 decision #11/#19: loop/no-progress defaults (M0
            // calibrated 2026-10-13, all kept — evidence/m0-observed-repeats.md);
            // escalate/window ceilings (10/10/10/50) are instance-only and
            // 0 = no ceiling.
            Map.entry("loopRepeatWarn", "2"),
            Map.entry("loopRepeatRefuse", "3"),
            Map.entry("loopRepeatEscalate", "5"),
            Map.entry("loopErrorRunWarn", "3"),
            Map.entry("loopErrorRunEscalate", "5"),
            Map.entry("loopStaleResultWarn", "2"),
            Map.entry("loopStaleResultEscalate", "5"),
            Map.entry("loopWindowSize", "20"),
            Map.entry("loopRepeatEscalateCeiling", "10"),
            Map.entry("loopErrorRunEscalateCeiling", "10"),
            Map.entry("loopStaleResultEscalateCeiling", "10"),
            Map.entry("loopWindowSizeCeiling", "50"),
            // PLAN-0630 M1: PLAN-0624 M3's constant, surfaced as a code default so the resolved/
            // effective views and the execution path share one value instead of two sources.
            Map.entry("wakeChainMaxDepth", "3"),
            // PLAN-0645 D45-01: default per-Session in-flight run cap (2 = the frozen single-flight
            // plus one parallel run); cap=1 restores exactly the pre-0645 behaviour, which is the
            // rollback valve — no code switch, one config write.
            Map.entry("maxConcurrentRunsPerSession", "2"),
            // PLAN-0630 M1: delegation budget ceilings; 0 = no clamp (the resolved value is used as-is).
            Map.entry("delegationMaxCountCeiling", "0"),
            Map.entry("delegationMaxDepthCeiling", "0"),
            // PLAN-0679 B-1: the provider-layer request fingerprint (run-level six-layer body
            // hash) is on by default; the Agent reads it through the run snapshot. It is a
            // workspace-writable behaviour switch, independent of the 0666 context-fingerprint
            // key (no linkage, per B-1).
            Map.entry("providerRequestFingerprintEnabled", "true")));

    @Autowired
    private ConfigJpaRepository repo;

    @Autowired
    private ConfigAuditRepository auditRepo;

    @Autowired
    private ProviderConnectionService providerConnectionService;

    @Autowired
    private ProviderCatalogService providerCatalog;

    @Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @Autowired
    private ConfigDomainSchema schemaValidator;

    /** PLAN-0556: administrator locks (read side only; writes go through ConfigLockAdminService). */
    @Autowired
    private ConfigLockService configLocks;

    @Autowired
    private EnvOverlayRegistry envOverlay;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EmbeddingProfileService embeddingProfiles;

    /**
     * PLAN-0552: transition switch. Default false = strict per-layer profile
     * connection resolution; true restores the legacy workspace->user fallback
     * for a short rollback window only.
     */
    @org.springframework.beans.factory.annotation.Value(
            "${cp.llm.profile-legacy-connection-fallback:false}")
    private boolean legacyConnectionFallback;

    // PLAN-0505 review D-2: transaction-scope advisory lock serializing config
    // read-modify-write (putLayerInternal) against cascade cleanup
    // (cleanupProfiles) for the same layer/domain/scope.
    @Autowired
    private EntityManager em;

    public record EffectiveConfig(String domain, String revision, String source,
                                  Map<String, String> entries) {}

    /** PLAN-0554: per-key read-only provenance for the config UI. */
    public record ConfigKeyMeta(String key, String source, boolean locked, boolean writable,
                                String reason, boolean instanceEligible, boolean defaultPresent,
                                boolean overridable, boolean adminLocked, String lockReason) {}

    /** PLAN-0556: whether a key may be locked, and why not when it may not. */
    public record Lockability(boolean lockable, String reason) {}

    static String stripJsoncComments(String jsonc) {
        String[] lines = jsonc.split("\n", -1);
        StringBuilder sb = new StringBuilder(jsonc.length());
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("//")) {
                sb.append('\n');
            } else {
                sb.append(line).append('\n');
            }
        }
        if (sb.length() > 0) {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    /** Merged view for the current context; env overlay applied (decision #22). */
    public Map<String, String> resolveDomain(String domain, UUID userId, UUID workspaceId) {
        EffectiveConfig effective = effective(domain, userId, workspaceId);
        return effective.entries();
    }

    /**
     * task-167 (DSD-1519 R1): the merged read face of {@code GET /api/v1/config/{domain}}
     * (no {@code layer}), with the documented code defaults on top.
     *
     * <p>Execution keeps calling {@link #resolveDomain}: this method is the only place that
     * adds {@link #READ_FACE_DEFAULTS}, and it never writes anything.</p>
     *
     * <p>A blank row counts as absent. Only the instance layer can delete a row; the user and
     * workspace layers clear by writing {@code ""} (they have no DELETE endpoint), so treating
     * {@code ""} as a value would pin the key to empty and make "cleared" indistinguishable from
     * "explicitly nothing".</p>
     */
    public Map<String, String> resolveDomainWithReadFaceDefaults(String domain, UUID userId, UUID workspaceId) {
        return mergeReadFaceDefaults(domain, resolveDomain(domain, userId, workspaceId));
    }

    /** Package-private so the read-face test can pin the merge without a database. */
    static Map<String, String> mergeReadFaceDefaults(String domain, Map<String, String> resolved) {
        if (resolved == null) {
            return null;
        }
        Map<String, String> readFace = READ_FACE_DEFAULTS.getOrDefault(domain, Map.of());
        if (readFace.isEmpty()) {
            return resolved;
        }
        Map<String, String> merged = new LinkedHashMap<>(resolved);
        readFace.forEach((key, value) -> {
            String current = merged.get(key);
            if (current == null || current.isBlank()) {
                merged.put(key, value);
            }
        });
        return merged;
    }

    /**
     * task-167: provenance face = execution defaults ∪ read-face defaults. {@link #meta} reports
     * these keys as {@code source=code} / {@code defaultPresent=true}; the merge order keeps the
     * execution map authoritative wherever both would define a key.
     */
    private static Map<String, String> withReadFaceDefaults(String domain, Map<String, String> execution) {
        Map<String, String> readFace = READ_FACE_DEFAULTS.getOrDefault(domain, Map.of());
        if (readFace.isEmpty()) {
            return execution;
        }
        Map<String, String> union = new LinkedHashMap<>(execution);
        readFace.forEach(union::putIfAbsent);
        return union;
    }

    public String resolve(String domain, String key, UUID userId, UUID workspaceId) {
        // PLAN-0307 T2.14 (P1-1): the single-key channel merges env first, so
        // env-locked keys cannot silently fall back to a DB value.
        String envValue = envOverlay.activeOverrides(domain).get(key);
        if (envValue != null) {
            return envValue;
        }
        // PLAN-0556: admin lock sits directly below env — the pinning instance
        // value outranks workspace/user rows (env still wins, decision #3).
        if (isAdminLocked(domain, key)) {
            String lockedValue = keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
            if (lockedValue != null) {
                return lockedValue;
            }
        }
        // D-928 / PLAN-0766: the hop order lives in ConfigLayerResolver
        // (workspace > workspace-default > user > instance).
        ConfigLayerResolver.LayerHit<String> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
                return workspaceId == null ? null
                        : keyOf(repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key));
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer)) {
                return userId == null ? null
                        : keyOf(repo.findByUserIdAndDomainAndConfigKey(userId, domain, key));
            }
            return keyOf(repo.findByLayerAndDomainAndConfigKey(layer, domain, key));
        });
        if (hit.value() != null) {
            return hit.value();
        }
        Map<String, String> defaults = CODE_DEFAULTS.getOrDefault(domain, Map.of());
        return defaults.get(key);
    }

    /** Raw single-layer entries for the UI (?layer=...) — no env overlay, no defaults. */
    public Map<String, String> layerEntries(String layer, String domain, UUID userId, UUID workspaceId) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity entity : rowsForLayer(layer, domain, userId, workspaceId)) {
            result.put(entity.getConfigKey(), entity.getConfigValue());
        }
        return result;
    }

    /**
     * PLAN-0307 T2.7 (decisions #3/#22/#37): run-payload delivery of explicit
     * single-layer rows for the given domains. Env-locked keys are omitted so
     * the receiver's env-derived base keeps winning (executor transparency);
     * domains without explicit rows are omitted entirely.
     */
    public Map<String, Map<String, String>> overrides(String layer, Collection<String> domains,
                                                       UUID userId, UUID workspaceId) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String domain : domains) {
            rejectEffectiveContextTemplates(domain);
            Map<String, String> entries = layerEntries(layer, domain, userId, workspaceId);
            if (entries.isEmpty()) {
                continue;
            }
            Set<String> envLocked = envOverriddenKeys(domain);
            if (!envLocked.isEmpty()) {
                entries.keySet().removeIf(envLocked::contains);
            }
            // PLAN-0556: locked keys are delivered by the effective chain
            // (instance pin), never as a user/workspace override.
            Set<String> adminLocked = adminLockReasons(domain).keySet();
            if (!adminLocked.isEmpty()) {
                entries.keySet().removeIf(adminLocked::contains);
            }
            if (!entries.isEmpty()) {
                result.put(domain, entries);
            }
        }
        return result;
    }

    /** Keys whose env overlay is currently active for the domain (decision #22). */
    public Set<String> envOverriddenKeys(String domain) {
        return envOverlay.activeOverrides(domain).keySet();
    }

    /** PLAN-0307 T2.14: env-effective values for the UI lock metadata (T2.17). */
    public Map<String, String> envOverridden(String domain) {
        return envOverlay.activeOverrides(domain);
    }

    // ------------------------------------------------------------------
    // PLAN-0556: administrator lock surface
    // ------------------------------------------------------------------

    /** Keys the lock page may offer: the domain's schema properties. */
    public java.util.SortedSet<String> candidateKeys(String domain) {
        return new java.util.TreeSet<>(schemaValidator.propertyNames(domain));
    }

    /**
     * Decision #8: a key is lockable only when it is a schema scalar that could
     * otherwise be overridden — not env-backed, not instance-only, not a secret
     * and not part of a whole-unit (profile/template) domain.
     */
    public Lockability lockability(String domain, String key) {
        if (!schemaValidator.propertyNames(domain).contains(key)) {
            return new Lockability(false, "NO_SCHEMA");
        }
        if (isProviderSecretKey(key)) {
            return new Lockability(false, "SECRET_KEY");
        }
        if (envOverlay.mappedKeys(domain).contains(key)) {
            return new Lockability(false, "ENV_LOCKED");
        }
        // task-1411：`model-config` 是「整块专属面板」域，但它的 `templates` 是 **string** 键 ——
        // 锁定粒度按 (domain, key) 本来就该按键判，所以这里不再对 dedicated 域一刀切；
        // 真正的「整块不可锁」由下面的 isScalarProperty 判定（object 键自然出局）。
        if (!schemaValidator.isScalarProperty(domain, key)) {
            return new Lockability(false, "WHOLE_UNIT");
        }
        if (isInstanceOnlyKey(domain, key) || INSTANCE_ONLY_DOMAINS.contains(domain)) {
            return new Lockability(false, "INSTANCE_ONLY");
        }
        if (!USER_WRITABLE_DOMAINS.contains(domain) && !WORKSPACE_WRITABLE_DOMAINS.contains(domain)) {
            return new Lockability(false, "NOT_OVERRIDABLE");
        }
        return new Lockability(true, null);
    }

    /** Current instance-layer value for a key (lock page value display/edit seed). */
    public String instanceValue(String domain, String key) {
        return keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
    }

    public boolean isAdminLocked(String domain, String key) {
        return adminLockReasons(domain).containsKey(key);
    }

    /**
     * Lock rows for a domain, or an empty map when the domain can never hold a
     * lock (whole-unit/instance-only/non-overridable/schema-less). The guard
     * keeps hot single-key readers ({@code resolve} from usage/telemetry/summary)
     * off the lock table entirely.
     */
    private Map<String, String> adminLockReasons(String domain) {
        // task-1411：同理，dedicated 不再作为「无锁」的理由；`model-config.templates` 必须可锁。
        boolean applicable = schemaValidator.hasSchema(domain)
                && (USER_WRITABLE_DOMAINS.contains(domain) || WORKSPACE_WRITABLE_DOMAINS.contains(domain));
        return applicable ? configLocks.lockReasons(domain) : Map.of();
    }

    private void rejectAdminLocked(String domain, java.util.Collection<String> keys) {
        Map<String, String> reasons = adminLockReasons(domain);
        if (reasons.isEmpty()) {
            return;
        }
        List<String> hit = keys.stream().filter(reasons::containsKey).sorted().toList();
        if (!hit.isEmpty()) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_KEY_LOCKED",
                    "Config keys are locked by an administrator: " + String.join(", ", hit)
                            + "; reason: " + reasons.get(hit.get(0)));
        }
    }

    public EffectiveConfig effective(String domain, UUID userId, UUID workspaceId) {
        rejectEffectiveContextTemplates(domain);
        Map<String, String> merged = new LinkedHashMap<>();
        List<ConfigEntity> rows = new ArrayList<>();
        String source = "default";

        // D-928 / PLAN-0766: merge low-to-high through the shared resolver order so the
        // workspace-default hop cannot drift from the single-key resolve() chain.
        for (String layer : ConfigLayerResolver.DB_LAYERS_LOW_TO_HIGH) {
            List<ConfigEntity> layerRows = rowsForLayer(layer, domain, userId, workspaceId);
            rows.addAll(layerRows);
            layerRows.forEach(e -> merged.put(e.getConfigKey(), e.getConfigValue()));
            if (!layerRows.isEmpty()) {
                source = layer;
            }
        }

        // PLAN-0556: an admin-locked key resolves to its instance pin, which
        // outranks user/workspace rows; the env overlay below still wins.
        Map<String, String> lockedKeys = adminLockReasons(domain);
        if (!lockedKeys.isEmpty()) {
            Map<String, String> instanceValues = new LinkedHashMap<>();
            rowsForLayer("instance", domain, null, null)
                    .forEach(e -> instanceValues.put(e.getConfigKey(), e.getConfigValue()));
            for (String lockedKey : lockedKeys.keySet()) {
                String pinned = instanceValues.get(lockedKey);
                if (pinned != null) {
                    merged.put(lockedKey, pinned);
                }
            }
        }

        if (applyEnvOverlay(domain, merged)) {
            source = "env";
        }

        CODE_DEFAULTS.getOrDefault(domain, Map.of()).forEach(merged::putIfAbsent);
        return new EffectiveConfig(domain, revisionOf(rows), source, merged);
    }

    /**
     * PLAN-0554: per-key provenance for one layer. The result is computed from
     * the same rows/env/defaults used by {@link #effective}; nothing is cached.
     * User/workspace meta never exposes instance-only keys.
     */
    public List<ConfigKeyMeta> meta(String layer, String domain, UUID userId, UUID workspaceId) {
        boolean instanceLayer = "instance".equals(layer);
        boolean userLayer = "user".equals(layer);
        boolean workspaceDefaultLayer = "workspace-default".equals(layer);
        boolean workspaceLayer = "workspace".equals(layer);

        Map<String, String> instance = rowsToMap(rowsForLayer("instance", domain, null, null));
        Map<String, String> user = userLayer || workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(rowsForLayer("user", domain, userId, null))
            : Map.of();
        Map<String, String> workspaceDefault = workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(rowsForLayer("workspace-default", domain, null, null))
            : Map.of();
        Map<String, String> workspace = workspaceLayer
            ? rowsToMap(rowsForLayer("workspace", domain, null, workspaceId))
            : Map.of();
        Map<String, String> env = envOverlay.activeOverrides(domain);
        Map<String, String> defaults = withReadFaceDefaults(domain, CODE_DEFAULTS.getOrDefault(domain, Map.of()));
        Map<String, String> adminLocked = adminLockReasons(domain);

        /**
         * task-1411 批 A：可见键集合也按**键**判定 ——
         * 本层落库的键永远可见（含 explicit-only 键）；
         * 上层与 code default 只把「非 explicit-only」的键带进来。
         * 旧实现的 {@code if (explicitOnly)} 分支把整个域一刀切，并域后必然二选一。
         */
        java.util.Set<String> keys = new java.util.TreeSet<>(ownLayerKeys(layer, instance, user, workspaceDefault, workspace));
        java.util.Set<String> inherited = new java.util.TreeSet<>();
        switch (layer) {
            case "instance" -> inherited.addAll(defaults.keySet());
            case "user" -> {
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            case "workspace-default" -> {
                inherited.addAll(user.keySet());
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            case "workspace" -> {
                inherited.addAll(workspaceDefault.keySet());
                inherited.addAll(user.keySet());
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            default -> { }
        }
        inherited.removeIf(key -> isExplicitOnlyKey(domain, key));
        keys.addAll(inherited);
        keys.addAll(env.keySet());

        List<ConfigKeyMeta> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (!instanceLayer && isInstanceOnlyKey(domain, key)) {
                continue;
            }
            boolean locked = env.containsKey(key);
            boolean adminLockedKey = adminLocked.containsKey(key);
            String source = locked ? "env"
                : isExplicitOnlyKey(domain, key) ? explicitSource(layer, key, instance, user, workspaceDefault, workspace)
                : sourceFor(layer, key, instance, user, workspaceDefault, workspace, defaults);
            boolean domainWritable = isLayerWritable(layer, domain);
            boolean instanceOnly = !instanceLayer && isInstanceOnlyKey(domain, key);
            boolean writable = domainWritable && !locked && !instanceOnly && !adminLockedKey;
            String reason = locked ? "ENV_LOCKED"
                : adminLockedKey ? "ADMIN_LOCKED"
                : !domainWritable ? "LAYER_NOT_WRITABLE"
                : instanceOnly ? "INSTANCE_ONLY" : null;
            boolean eligible = instanceLayer && !INSTANCE_DEDICATED_DOMAINS.contains(domain);
            boolean overridable = instanceLayer
                && !isInstanceOnlyKey(domain, key)
                && !INSTANCE_ONLY_DOMAINS.contains(domain)
                && (USER_WRITABLE_DOMAINS.contains(domain) || WORKSPACE_WRITABLE_DOMAINS.contains(domain));
            result.add(new ConfigKeyMeta(key, source, locked, writable, reason, eligible,
                defaults.containsKey(key), overridable, adminLockedKey,
                adminLockedKey ? adminLocked.get(key) : null));
        }
        return result;
    }

    private static Map<String, String> rowsToMap(List<ConfigEntity> rows) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity row : rows) {
            result.put(row.getConfigKey(), row.getConfigValue());
        }
        return result;
    }

    /** task-1411 批 A：某一层自己落库的键（不做任何回落）。 */
    private static Set<String> ownLayerKeys(String layer,
                                            Map<String, String> instance,
                                            Map<String, String> user,
                                            Map<String, String> workspaceDefault,
                                            Map<String, String> workspace) {
        return switch (layer) {
            case "instance" -> instance.keySet();
            case "user" -> user.keySet();
            case "workspace-default" -> workspaceDefault.keySet();
            case "workspace" -> workspace.keySet();
            default -> Set.of();
        };
    }

    private static String explicitSource(String layer, String key,
                                          Map<String, String> instance,
                                          Map<String, String> user,
                                          Map<String, String> workspaceDefault,
                                          Map<String, String> workspace) {
        return switch (layer) {
            case "instance" -> instance.containsKey(key) ? "instance" : "none";
            case "user" -> user.containsKey(key) ? "user" : "none";
            case "workspace-default" -> workspaceDefault.containsKey(key) ? "workspace-default" : "none";
            case "workspace" -> workspace.containsKey(key) ? "workspace" : "none";
            default -> "none";
        };
    }

    private static String sourceFor(String layer, String key,
                                    Map<String, String> instance,
                                    Map<String, String> user,
                                    Map<String, String> workspaceDefault,
                                    Map<String, String> workspace,
                                    Map<String, String> defaults) {
        return switch (layer) {
            case "instance" -> instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "user" -> user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "workspace-default" -> workspaceDefault.containsKey(key) ? "workspace-default"
                : user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "workspace" -> workspace.containsKey(key) ? "workspace"
                : workspaceDefault.containsKey(key) ? "workspace-default"
                : user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            default -> "none";
        };
    }

    private static void rejectEffectiveContextTemplates(String domain) {
        if ("context-templates".equals(domain)) {
            throw new ConfigAccessException("Context templates must be read from one explicit config layer");
        }
    }

    /**
     * task-1411 批 B：`model-config` 并掉了 `model-config`，但模板三个键仍由
     * {@code ApiRequestTemplateService} 承接（内置投影 / 发布校验 / 引用计数）。
     *
     * <p>转发从「按域」改成「按 key」：含模板键时先把这部分交给模板服务，剩下的键继续走通用路径
     * —— 否则 `model-config` 的 `profile` 会被送进模板校验，而模板服务的 KEYS 白名单只认三个键。</p>
     *
     * @return 仍需通用路径处理的键（可能为空）
     */
    private Map<String, String> forwardTemplateKeys(String layer, String domain, Map<String, String> entries,
                                                    String changedBy, UUID userId, UUID workspaceId,
                                                    String atomSource) {
        if (!MODEL_CONFIG_DOMAIN.equals(domain)) {
            return entries;
        }
        Map<String, String> templateEntries = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            if (TEMPLATE_KEYS.contains(entry.getKey())) {
                templateEntries.put(entry.getKey(), entry.getValue());
            }
        }
        if (templateEntries.isEmpty()) {
            return entries;
        }
        apiRequestTemplates.getObject().putLayer(layer, templateEntries, changedBy, userId, workspaceId, atomSource);
        if (templateEntries.size() == entries.size()) {
            return null;
        }
        Map<String, String> rest = new LinkedHashMap<>(entries);
        rest.keySet().removeAll(TEMPLATE_KEYS);
        return rest;
    }

    private boolean applyEnvOverlay(String domain, Map<String, String> merged) {
        // PLAN-0307 T2.14: overlay source is the registry (decision #22); the
        // merge chain stays env > workspace > user > instance > code default.
        Map<String, String> overrides = envOverlay.activeOverrides(domain);
        overrides.forEach(merged::put);
        return !overrides.isEmpty();
    }

    private static String revisionOf(List<ConfigEntity> rows) {
        long maxUpdatedAt = rows.stream()
            .map(ConfigEntity::getUpdatedAt)
            .filter(Objects::nonNull)
            .mapToLong(java.time.Instant::toEpochMilli)
            .max()
            .orElse(0L);
        return maxUpdatedAt + ":" + rows.size();
    }

    private static String keyOf(Optional<ConfigEntity> entity) {
        return entity.map(ConfigEntity::getConfigValue).orElse(null);
    }

    private List<ConfigEntity> rowsForLayer(String layer, String domain, UUID userId, UUID workspaceId) {
        List<ConfigEntity> rows = new ArrayList<>(switch (layer) {
            case "instance" -> repo.findByLayerAndDomain("instance", domain);
            case "workspace-default" -> repo.findByLayerAndDomain("workspace-default", domain);
            case "user" -> userId == null ? List.of() : repo.findByUserIdAndDomain(userId, domain);
            case "workspace" -> workspaceId == null ? List.of() : repo.findByWorkspaceIdAndDomain(workspaceId, domain);
            default -> List.of();
        });
        rows.sort(Comparator.comparing(ConfigEntity::getConfigKey));
        return rows;
    }

    // ------------------------------------------------------------------
    // Writes
    // ------------------------------------------------------------------

    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId) {
        putLayer(layer, domain, entries, changedBy, userId, workspaceId, null);
    }

    /**
     * task-309: same write, tagged with the door whose atom gate authorized it ({@code h1}|{@code h2}|
     * {@code h3}). Callers without an atom gate pass {@code null} and keep the untagged overload.
     */
    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId, String atomSource) {
        putLayerInternal(layer, domain, entries, changedBy, userId, workspaceId, false, atomSource);
    }

    /**
     * PLAN-0556: the lock endpoint is the only writer of a locked instance
     * value, so its value write bypasses the admin-lock guard while every other
     * guard (env, scope, schema, secrets, instructions) still applies.
     */
    @Transactional
    public void putInstanceLockValue(String domain, String key, String value, String changedBy) {
        putLayerInternal("instance", domain, Map.of(key, value), changedBy, null, null, true, null);
    }

    private void putLayerInternal(String layer, String domain, Map<String, String> entries,
                                  String changedBy, UUID userId, UUID workspaceId,
                                  boolean bypassAdminLock, String atomSource) {
        Set<String> envLocked = envOverriddenKeys(domain);
        if (!envLocked.isEmpty()) {
            List<String> lockedKeys = new ArrayList<>();
            for (String key : entries.keySet()) {
                if (envLocked.contains(key)) {
                    lockedKeys.add(key);
                }
            }
            if (!lockedKeys.isEmpty()) {
                lockedKeys.sort(String::compareTo);
                throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_ENV_LOCKED",
                    "Env-locked config keys cannot be written: " + String.join(", ", lockedKeys));
            }
        }
        if (!bypassAdminLock) {
            rejectAdminLocked(domain, entries.keySet());
        }
        // D-928 / PLAN-0766: the domain guard runs before any layer-specific dispatch so a
        // non-writable domain can never reach the template services through this layer.
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !WORKSPACE_DEFAULT_WRITABLE_DOMAINS.contains(domain)
                && !allowsTemplateOnlyWrite(layer, domain, entries)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        entries = forwardTemplateKeys(layer, domain, entries, changedBy, userId, workspaceId, atomSource);
        if (entries == null) {
            return;
        }
        validateLayerScope(layer, domain, entries, userId, workspaceId);
        rejectProviderSecrets(domain, entries);
        validateInstructionsScope(layer, domain, entries);
        Map<String, String> effectiveEntries = entries;
        Set<String> clearLlmKeys = new java.util.LinkedHashSet<>();
        if ("model-config".equals(domain)) {
            effectiveEntries = new LinkedHashMap<>(entries);
            // PLAN-0504: an empty profile value clears the layer row so the
            // layer inherits again (embedding round-4 item 1 semantics).
            // PLAN-0523 T2.1: imageProfile/modelParams follow the same
            // whole-unit clear semantics (blank clears; "{}" clears modelParams).
            String profileRaw = effectiveEntries.get("profile");
            if (profileRaw != null && profileRaw.isBlank()) {
                effectiveEntries.remove("profile");
                clearLlmKeys.add("profile");
            }
            String imageRaw = effectiveEntries.get("imageProfile");
            if (imageRaw != null && imageRaw.isBlank()) {
                effectiveEntries.remove("imageProfile");
                clearLlmKeys.add("imageProfile");
            }
            String modelParamsRaw = effectiveEntries.get("modelParams");
            if (modelParamsRaw != null
                    && (modelParamsRaw.isBlank() || modelParamsRaw.trim().equals("{}"))) {
                effectiveEntries.remove("modelParams");
                clearLlmKeys.add("modelParams");
            }
        }
        List<String> errors = validateBySchema(domain, effectiveEntries);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(
                "Schema validation failed: " + String.join("; ", errors));
        }
        if ("agent-config".equals(domain)) {
            validateDefaultParticipants(layer, effectiveEntries);
        }
        if ("context-templates".equals(domain)) {
            validateContextTemplateUpdate(layer, effectiveEntries, userId, workspaceId);
        }
        if ("model-config".equals(domain)) {
            List<String> providerErrors = validateProviderProfile(
                layer, effectiveEntries, userId, workspaceId);
            if (!providerErrors.isEmpty()) {
                throw new IllegalArgumentException(
                    "Provider validation failed: " + String.join("; ", providerErrors));
            }
        }
        if ("embedding".equals(domain)) {
            if (effectiveEntries.isEmpty()) {
                // An empty PUT replaces the layer profile with nothing: delete
                // the whole-unit row so the layer inherits again (round-4 item 1).
                deleteKey(layer, "embedding", "profile", changedBy, userId, workspaceId);
                return;
            }
            validateEmbeddingLayer(layer, effectiveEntries);
        }
        putLayerInternal(layer, domain, effectiveEntries, changedBy, userId, workspaceId, atomSource);
        for (String key : clearLlmKeys) {
            deleteKey(layer, "model-config", key, changedBy, userId, workspaceId);
        }
        publishLoggingChanged(domain, layer);
    }

    /**
     * PLAN-0485 round-4 item 1: the embedding domain only carries the whole
     * profile unit. A PUT must replace that layer's profile atomically — an
     * empty map clears it to inherit, anything else must be exactly the
     * complete three-field profile (no partial key writes/merges).
     */
    private void validateEmbeddingLayer(String layer, Map<String, String> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Set<String> keys = entries.keySet();
        if (keys.size() != 1 || !keys.contains("profile")) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST", "Embedding config accepts only the whole profile unit");
        }
        String value = entries.get("profile");
        if (value == null || value.isBlank()) {
            return;
        }
        embeddingProfiles.parseProfile(value);
    }

    private void validateContextTemplateUpdate(String layer, Map<String, String> proposedEntries,
                                               UUID userId, UUID workspaceId) {
        JsonNode proposedTemplates = parseJsonValue(proposedEntries.get("templates"), "templates");
        JsonNode oldTemplates = parseJsonValue(
                layerEntries(layer, "context-templates", userId, workspaceId).get("templates"), "templates");
        if (!proposedTemplates.isArray() || !oldTemplates.isArray()) {
            throw new IllegalArgumentException("context-templates.templates must be an array");
        }

        Map<String, JsonNode> oldRevisions = templateRevisions(oldTemplates);
        Map<String, JsonNode> newRevisions = templateRevisions(proposedTemplates);
        Map<String, Integer> oldLatest = templateLatestVersions(oldTemplates);
        Map<String, Integer> newLatest = templateLatestVersions(proposedTemplates);
        for (Map.Entry<String, JsonNode> old : oldRevisions.entrySet()) {
            if (!old.getValue().equals(newRevisions.get(old.getKey()))) {
                throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                        "CONTEXT_TEMPLATE_REVISION_IMMUTABLE",
                        "Existing context template revisions cannot be changed or deleted");
            }
        }
        for (Map.Entry<String, Integer> latest : newLatest.entrySet()) {
            int previous = oldLatest.getOrDefault(latest.getKey(), 0);
            if (latest.getValue() > previous && latest.getValue() != previous + 1) {
                throw new IllegalArgumentException("A context template update must append exactly the next version");
            }
        }
        validateTemplateDefaults(layer, proposedEntries, proposedTemplates);
    }

    private void validateTemplateDefaults(String layer, Map<String, String> entries, JsonNode templates) {
        if ("workspace".equals(layer)
                && (entries.containsKey("defaultTemplate") || entries.containsKey("userDefault")
                || (entries.containsKey("providerModelDefaults")
                && !parseJsonValue(entries.get("providerModelDefaults"), "providerModelDefaults").isEmpty()))) {
            throw new IllegalArgumentException("Workspace context templates cannot define defaults in v1");
        }
        if ("user".equals(layer) && entries.containsKey("defaultTemplate")) {
            throw new IllegalArgumentException("defaultTemplate is reserved for the instance layer");
        }
        if ("instance".equals(layer)
                && (entries.containsKey("userDefault") || entries.containsKey("providerModelDefaults"))) {
            throw new IllegalArgumentException("Instance context templates may define only defaultTemplate");
        }
        if (entries.containsKey("userDefault")) {
            JsonNode ref = parseJsonValue(entries.get("userDefault"), "userDefault");
            if (!"user".equals(ref.path("layer").asText())) {
                throw new IllegalArgumentException("userDefault must reference a user-layer template");
            }
            requireTemplateReference(templates, ref);
        }
        if (entries.containsKey("defaultTemplate")) {
            JsonNode ref = parseJsonValue(entries.get("defaultTemplate"), "defaultTemplate");
            if (!"instance".equals(ref.path("layer").asText())) {
                throw new IllegalArgumentException("defaultTemplate must reference an instance-layer template");
            }
            requireTemplateReference(templates, ref);
        }
        if (entries.containsKey("providerModelDefaults")) {
            JsonNode defaults = parseJsonValue(entries.get("providerModelDefaults"), "providerModelDefaults");
            Set<String> providerModels = new HashSet<>();
            for (JsonNode item : defaults) {
                String pair = item.path("provider").asText().toLowerCase(Locale.ROOT)
                        + "\u0000" + item.path("model").asText().toLowerCase(Locale.ROOT);
                if (!providerModels.add(pair)) {
                    throw new IllegalArgumentException("Duplicate provider/model context template default");
                }
                JsonNode ref = objectMapper.createObjectNode()
                        .put("templateId", item.path("templateId").asText())
                        .put("version", item.path("version").asInt());
                requireTemplateReference(templates, ref);
            }
        }
    }

    private void requireTemplateReference(JsonNode templates, JsonNode ref) {
        String id = ref.path("templateId").asText();
        int version = ref.path("version").asInt();
        for (JsonNode template : templates) {
            if (id.equalsIgnoreCase(template.path("id").asText())
                    && version == template.path("version").asInt()) {
                return;
            }
        }
        throw new IllegalArgumentException("Context template default references a missing revision");
    }

    private JsonNode parseJsonValue(String value, String key) {
        if (value == null) {
            return objectMapper.createArrayNode();
        }
        try {
            return objectMapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("context-templates." + key + " must be valid JSON", e);
        }
    }

    private Map<String, JsonNode> templateRevisions(JsonNode templates) {
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode template : templates) {
            String id = template.path("id").asText().toLowerCase(Locale.ROOT);
            int version = template.path("version").asInt();
            if (result.putIfAbsent(id + ":" + version, template) != null) {
                throw new IllegalArgumentException("Duplicate context template id/version");
            }
        }
        return result;
    }

    private Map<String, Integer> templateLatestVersions(JsonNode templates) {
        Map<String, Integer> result = new HashMap<>();
        for (JsonNode template : templates) {
            result.merge(template.path("id").asText().toLowerCase(Locale.ROOT),
                    template.path("version").asInt(), Math::max);
        }
        return result;
    }

    /** PLAN-0307 T2.15: notify listeners after a logging instance-layer write. */
    private void publishLoggingChanged(String domain, String layer) {
        if ("logging".equals(domain) && "instance".equals(layer)) {
            events.publishEvent(new LoggingConfigChangedEvent("config-write"));
        }
    }

    private void validateLayerScope(String layer, String domain, Map<String, String> entries,
                                    UUID userId, UUID workspaceId) {
        switch (layer) {
            case "instance" -> {
                // ADMIN-only; enforced by the controller.
                // PLAN-0364 决策 #9（supersede PLAN-0337 选项①）：取消 instance 层的
                // workspace-only 拒绝——approval-policy 在 instance 层可写默认，审计来源层
                // 由 DbPolicyContextProvider 按 effective(...).source 回填。
            }
            case "user", "workspace" -> {
                // PLAN-0343 decision #11: pricing is instance-only (bill rates
                // are an operations concern; user/workspace layers never carry them).
                if (INSTANCE_ONLY_DOMAINS.contains(domain)) {
                    throw new ConfigAccessException(
                        "Domain is instance-only and cannot be written at layer " + layer + ": " + domain);
                }
                if ("user".equals(layer)) {
                    if (userId == null) {
                        throw new ConfigAccessException("User scope requires a user_id");
                    }
                    if (!USER_WRITABLE_DOMAINS.contains(domain)) {
                        throw new ConfigAccessException("Domain is not writable at the user layer: " + domain);
                    }
                } else {
                    if (workspaceId == null) {
                        throw new ConfigAccessException("Workspace scope requires a workspace_id");
                    }
                    if (!WORKSPACE_WRITABLE_DOMAINS.contains(domain) && !allowsTemplateOnlyWrite(layer, domain, entries)) {
                        throw new ConfigAccessException("Domain is not writable at the workspace layer: " + domain);
                    }
                }
            }
            case "workspace-default" -> {
                // D-928 / PLAN-0766 (task-183) + T2.4: exactly the four WORKSPACE_WRITABLE ∩
                // UI_DOMAINS behavior domains, with its own 400 code (task-158 contract)
                // instead of the generic 403 mapping; context-templates is excluded
                // (service-only, no generic read face).
                if (!WORKSPACE_DEFAULT_WRITABLE_DOMAINS.contains(domain)) {
                    throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                            "DOMAIN_NOT_WORKSPACE_WRITABLE",
                            "Domain is not writable at the workspace-default layer: " + domain);
                }
            }
            default -> throw new IllegalArgumentException("Unknown config layer: " + layer);
        }
    }

    private void validateInstructionsScope(String layer, String domain, Map<String, String> entries) {
        Set<String> instanceOnly = INSTANCE_ONLY_KEYS.getOrDefault(domain, Set.of());
        if (instanceOnly.isEmpty() || "instance".equals(layer)) {
            return;
        }
        for (String key : instanceOnly) {
            if (entries.containsKey(key)) {
                throw new ConfigAccessException(
                    "Key is instance-only and cannot be written at layer " + layer + ": " + key);
            }
        }
    }

    private void rejectProviderSecrets(String domain, Map<String, String> entries) {
        boolean containsSecret = entries.keySet().stream().anyMatch(ConfigService::isProviderSecretKey);
        if (containsSecret) {
            throw new ConfigOwnershipException(
                "Provider credentials are stored in provider_connections, not in config layers");
        }
    }

    private static boolean isProviderSecretKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT);
        if (normalized.contains("apikey")
                || normalized.contains("secret")
                || normalized.contains("password")) {
            return true;
        }
        // maxTokens is a generation parameter, not a credential; runMaxTokens is
        // the PLAN-0492 run-budget parameter (same rule).
        if (normalized.contains("maxtoken")) {
            return false;
        }
        return normalized.contains("token");
    }

    /**
     * PLAN-0504: the model-config default identity is one whole profile unit
     * (decision #2/#4 — legacy provider/base-URL keys are retired, no compat
     * reads). A present profile must parse completely; its providerId must be
     * in the CP provider catalog (PLAN-0503 single-source accept set) and
     * user/workspace layers additionally require a ready connection visible at
     * that layer (decision #11: instance writes skip the connection check —
     * the consumer scope resolves the connection at run time).
     */
    private List<String> validateProviderProfile(String layer, Map<String, String> entries,
                                                 UUID userId, UUID workspaceId) {
        List<String> errors = new ArrayList<>();
        String raw = entries.get("profile");
        if (raw != null && !raw.isBlank()) {
            LlmProfile profile = parseLlmProfile(raw);
            if (profile != null) {
                Set<String> supported = providerCatalog.providerIds();
                if (!supported.contains(profile.providerId())) {
                    errors.add("profile.providerId is unsupported: " + profile.providerId());
                } else if (requiresReadyConnection(layer)
                        && !hasReadyProfileConnection(profile, layer, userId, workspaceId)) {
                    // PLAN-0307 T2.24 (review P1-5): provider readiness is grounded
                    // in provider_connections, not config keys (decision #21/#37).
                    errors.add("No ready provider connection for profile: "
                        + profile.providerId() + "/" + profile.connectionKey());
                }
            }
        }
        String imageRaw = entries.get("imageProfile");
        if (imageRaw != null && !imageRaw.isBlank()) {
            // PLAN-0523 decision #7/#14: imageProfile is the instance-layer global
            // default; user/workspace writes are rejected. Like the instance-layer
            // profile (decision #11), connection readiness is resolved at run time.
            if (requiresReadyConnection(layer)) {
                errors.add("imageProfile is instance-layer only");
            } else {
                LlmProfile imageProfile = parseProfileUnit(imageRaw, "imageProfile");
                if (imageProfile != null
                        && !providerCatalog.providerIds().contains(imageProfile.providerId())) {
                    errors.add("imageProfile.providerId is unsupported: " + imageProfile.providerId());
                }
            }
        }
        return errors;
    }

    private static boolean requiresReadyConnection(String layer) {
        return "user".equals(layer) || "workspace".equals(layer) || "workspace-default".equals(layer);
    }

    /**
     * PLAN-0552: strict mode resolves the ready connection only inside the
     * profile's own layer owner. Workspace profiles never borrow user
     * connections, user profiles never borrow workspace connections, and
     * instance profiles are validated at run time (no layer connection).
     * The transition switch restores the legacy workspace->user fallback.
     */
    private boolean hasReadyProfileConnection(LlmProfile profile, String layer,
                                              UUID userId, UUID workspaceId) {
        if (legacyConnectionFallback) {
            return legacyReadyProfileConnection(profile, userId, workspaceId);
        }
        // D-922 / task-152: the layer's own connection first, INSTANCE only as the last fallback.
        if ("workspace".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        // PLAN-0766: a workspace-default profile resolves like a workspace profile (owner =
        // the current WORKSPACE connection); INSTANCE stays the only fallback.
        if ("workspace-default".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace-default", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        if ("user".equals(layer)) {
            return userId != null && providerConnectionService.findReadyForProfileScope(
                    "user", userId.toString(), workspaceId == null ? null : workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        return false;
    }

    /** Legacy (PLAN-0307) workspace-first then user fallback; rollback only. */
    private boolean legacyReadyProfileConnection(LlmProfile profile, UUID userId, UUID workspaceId) {
        if (workspaceId != null && providerConnectionService.findReadyByKey(
                ProviderConnection.OWNER_WORKSPACE, workspaceId.toString(),
                profile.providerId(), profile.connectionKey()).isPresent()) {
            return true;
        }
        return userId != null && providerConnectionService.findReadyByKey(
                ProviderConnection.OWNER_USER, userId.toString(),
                profile.providerId(), profile.connectionKey()).isPresent();
    }

    // ------------------------------------------------------------------
    // PLAN-0504: model-config default profile (connection-level identity)
    // ------------------------------------------------------------------

    /** One complete model-config default profile unit. */
    public record LlmProfile(String providerId, String connectionKey, String model) {}

    /** Effective profile with the config layer it resolved from. */
    public record EffectiveLlmProfile(LlmProfile profile, String profileScope) {}

    /** Effective profile resolved to a concrete ready connection. */
    public record ResolvedLlmProfile(String providerId, String connectionKey, String model,
                                     String providerConnectionId, String connectionOwnerType,
                                     String connectionOwnerId, long connectionRevision,
                                     String profileScope) {}

    /**
     * Parse and validate one layer's `profile` value. Empty/absent means the
     * layer inherits; anything present must be the complete three-field unit
     * (no partial writes, no field merging — decision #4).
     */
    public LlmProfile parseLlmProfile(String raw) {
        return parseProfileUnit(raw, "LLM profile");
    }

    /**
     * PLAN-0523 T2.1: shared whole-unit parser for the identical
     * providerId/connectionKey/model shape used by `profile` and
     * `imageProfile`.
     */
    private LlmProfile parseProfileUnit(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", fieldName + " is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw invalidProfileUnit(fieldName);
        }
        String providerId = node.path("providerId").asText(null);
        String connectionKey = node.path("connectionKey").asText(null);
        String model = node.path("model").asText(null);
        if (providerId == null || providerId.isBlank()
                || connectionKey == null || connectionKey.isBlank()
                || model == null || model.isBlank()
                || node.size() != 3) {
            throw invalidProfileUnit(fieldName);
        }
        return new LlmProfile(providerId, connectionKey, model);
    }

    private CpApiException invalidProfileUnit(String fieldName) {
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                fieldName + " must be a complete providerId/connectionKey/model unit");
    }

    private CpApiException invalidLlmProfile() {
        return invalidProfileUnit("LLM profile");
    }

    /**
     * Effective whole-layer profile: workspace wins whole, else user, else
     * instance; layers never merge fields and a blank row counts as absent.
     */
    public EffectiveLlmProfile effectiveLlmProfile(UUID userId, UUID workspaceId) {
        ConfigLayerResolver.LayerHit<LlmProfile> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer) && workspaceId == null) {
                return null;
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer) && userId == null) {
                return null;
            }
            Optional<ConfigEntity> row = findExisting(layer, "model-config", "profile", userId, workspaceId);
            if (row.isEmpty()) {
                return null;
            }
            String raw = row.get().getConfigValue();
            return raw == null || raw.isBlank() ? null : parseLlmProfile(raw);
        });
        return new EffectiveLlmProfile(hit.value(), hit.layer());
    }

    /**
     * Resolve the effective profile to a concrete usable connection in the
     * profile's own layer (decision #4, 2026-10-26): workspace -> workspace,
     * user -> user, instance -> the consuming user's USER connection. A profile
     * that cannot be resolved fails with LLM_PROFILE_CONFLICT instead of
     * silently falling back to another owner. The transition switch restores
     * the legacy workspace->user fallback.
     */
    public ResolvedLlmProfile resolveLlmProfile(UUID userId, UUID workspaceId) {
        EffectiveLlmProfile effective = effectiveLlmProfile(userId, workspaceId);
        if (effective.profile() == null) {
            return null;
        }
        LlmProfile profile = effective.profile();
        ProviderConnection connection = legacyConnectionFallback
                ? legacyResolveConnection(profile, userId, workspaceId)
                : strictResolveConnection(profile, effective.profileScope(), userId, workspaceId);
        if (connection == null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "LLM_PROFILE_CONFLICT",
                    "No usable provider connection matches the profile");
        }
        return new ResolvedLlmProfile(
                profile.providerId(), profile.connectionKey(), profile.model(),
                connection.getId().toString(), connection.getOwnerType(), connection.getOwnerId(),
                connection.getRevision(), effective.profileScope());
    }

    private ProviderConnection strictResolveConnection(LlmProfile profile, String profileScope,
                                                       UUID userId, UUID workspaceId) {
        // D-922 / task-152: the connection belongs to the profile's layer (workspace profile ->
        // WORKSPACE, user or instance profile -> consuming USER per T1.5); INSTANCE is the last
        // fallback. There is no cross-layer workspace<->user search.
        if (!"workspace".equals(profileScope) && !"workspace-default".equals(profileScope)
                && !"user".equals(profileScope) && !"instance".equals(profileScope)) {
            return null;
        }
        return providerConnectionService.findReadyForProfileScope(profileScope,
                userId == null ? null : userId.toString(),
                workspaceId == null ? null : workspaceId.toString(),
                profile.providerId(), profile.connectionKey()).orElse(null);
    }

    private ProviderConnection legacyResolveConnection(LlmProfile profile, UUID userId,
                                                       UUID workspaceId) {
        ProviderConnection connection = workspaceId == null ? null
                : providerConnectionService.findReadyByKey(
                        ProviderConnection.OWNER_WORKSPACE, workspaceId.toString(),
                        profile.providerId(), profile.connectionKey()).orElse(null);
        if (connection == null && userId != null) {
            connection = providerConnectionService.findReadyByKey(
                    ProviderConnection.OWNER_USER, userId.toString(),
                    profile.providerId(), profile.connectionKey()).orElse(null);
        }
        return connection;
    }

    public static class ConfigOwnershipException extends IllegalArgumentException {
        public ConfigOwnershipException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------
    // PLAN-0505: model-config.profile cleanup on connection delete
    // ------------------------------------------------------------------

    /** A profile row that points at the deleted connection, with its scope. */
    public record ProfileHit(String layer, UUID userId, UUID workspaceId) {}

    private boolean profileTargetsConnection(String raw, String providerId, String connectionKey) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            LlmProfile profile = parseLlmProfile(raw);
            return profile.providerId().equals(providerId) && profile.connectionKey().equals(connectionKey);
        } catch (CpApiException malformed) {
            // A malformed profile row is skipped (M1): it neither counts as a
            // hit nor blocks the delete; the row stays for its owner to fix.
            return false;
        }
    }

    /**
     * PLAN-0505 review fix (decision #1 supersede): {@code connectionKey} is
     * only unique per {@code (owner_type, owner_id, provider_id)} and a
     * user/workspace profile resolves against its OWNER's own connection
     * ({@code findReadyByKey} in the row owner's scope), so a same-key row of
     * another user points at a different, surviving connection. Only the
     * instance layer is global; user/workspace rows count as hits only when
     * their owner scope matches the deleted connection's owner.
     */
    private boolean profileOwnedByDeletedConnection(ProfileHit hit, String ownerType, UUID ownerId) {
        if ("instance".equals(hit.layer()) || "workspace-default".equals(hit.layer())) {
            // PLAN-0766: the workspace-default layer is one deployment-wide row set, global
            // in exactly the same sense as the instance layer.
            return true;
        }
        if ("user".equals(hit.layer())) {
            return "USER".equalsIgnoreCase(ownerType) && ownerId != null && ownerId.equals(hit.userId());
        }
        return "WORKSPACE".equalsIgnoreCase(ownerType) && ownerId != null && ownerId.equals(hit.workspaceId());
    }

    /**
     * PLAN-0505 delete-impact profile scan (T2.1): rows in the instance, user
     * and workspace layers whose {@code profile} unit points at this
     * connection (providerId + connectionKey match, owner-correlated for the
     * user/workspace layers — see {@link #profileOwnedByDeletedConnection}).
     * Malformed rows are skipped. Read-only.
     */
    public List<ProfileHit> profileImpact(String providerId, String connectionKey,
            String ownerType, UUID ownerId) {
        List<ProfileHit> hits = new ArrayList<>();
        for (ConfigEntity row : repo.findByLayerAndDomain("instance", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && profileTargetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                hits.add(new ProfileHit("instance", null, null));
            }
        }
        for (ConfigEntity row : repo.findByLayerAndDomain("user", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && profileTargetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                var hit = new ProfileHit("user", row.getUserId(), null);
                if (profileOwnedByDeletedConnection(hit, ownerType, ownerId)) {
                    hits.add(hit);
                }
            }
        }
        for (ConfigEntity row : repo.findByLayerAndDomain("workspace", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && profileTargetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                var hit = new ProfileHit("workspace", null, row.getWorkspaceId());
                if (profileOwnedByDeletedConnection(hit, ownerType, ownerId)) {
                    hits.add(hit);
                }
            }
        }
        // PLAN-0766: the shared default layer is global (same shape as the instance layer).
        for (ConfigEntity row : repo.findByLayerAndDomain("workspace-default", "model-config")) {
            if ("profile".equals(row.getConfigKey())
                    && profileTargetsConnection(row.getConfigValue(), providerId, connectionKey)) {
                hits.add(new ProfileHit("workspace-default", null, null));
            }
        }
        return hits;
    }

    /**
     * PLAN-0505 cascade cleanup for one connection (T2.2): deletes every
     * profile row that {@link #profileImpact} would report. Idempotent on
     * missing rows; malformed rows are skipped (they neither match nor block).
     * Runs inside the caller's delete transaction; config audit rows are
     * written by the shared deleteKey path. The owner scope is locked with the
     * same domain advisory lock that {@code putLayerInternal} takes, so a
     * concurrent profile write cannot resurrect a row pointing at the deleted
     * connection (review D-2).
     */
    public int cleanupProfiles(String providerId, String connectionKey,
            String ownerType, UUID ownerId, String changedBy) {
        for (ProfileHit candidate : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            lockDomainScope(candidate.layer(), "model-config", candidate.userId(), candidate.workspaceId());
        }
        int removed = 0;
        for (ProfileHit hit : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            Optional<ConfigEntity> existing = findExisting(hit.layer(), "model-config", "profile",
                    hit.userId(), hit.workspaceId());
            if (existing.isPresent()
                    && profileTargetsConnection(existing.get().getConfigValue(), providerId, connectionKey)) {
                deleteKey(hit.layer(), "model-config", "profile", changedBy, hit.userId(), hit.workspaceId());
                removed++;
            }
        }
        return removed;
    }

    /**
     * PLAN-0505 review D-2: transaction advisory lock keyed by
     * {@code layer:scope:domain}, same derivation shape as
     * {@code ApiRequestTemplateService.lockScope} (different domain string, so
     * the two lock families never collide). Serializes config
     * read-modify-write ({@code putLayerInternal}) against cascade cleanup for
     * one scope; a writer holds at most its own scope's lock, and the delete
     * path takes owner scopes only, so no lock cycle is possible.
     */
    private void lockDomainScope(String layer, String domain, UUID userId, UUID workspaceId) {
        // PostgreSQL-only advisory lock, same dialect guard as
        // ApiRequestTemplateService.lockScope (H2 test databases lack the
        // function; there the pessimistic-row-lock-only semantics remain).
        if (em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                .getJdbcServices().getDialect() instanceof org.hibernate.dialect.PostgreSQLDialect) {
            String owner = layer + ":"
                    + ("user".equals(layer) ? userId : "workspace".equals(layer) ? workspaceId : "instance")
                    + ":" + domain;
            em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:owner, 0))")
                    .setParameter("owner", owner).getSingleResult();
        }
    }

    /** Layer/domain/scope violation (mapped to 403 by the controller). */
    public static class ConfigAccessException extends IllegalArgumentException {
        public ConfigAccessException(String message) {
            super(message);
        }
    }

    private void putLayerInternal(String layer, String domain, Map<String, String> entries,
                                  String changedBy, UUID userId, UUID workspaceId, String atomSource) {
        entries = forwardTemplateKeys(layer, domain, entries, changedBy, userId, workspaceId, atomSource);
        if (entries == null) {
            return;
        }
        lockDomainScope(layer, domain, userId, workspaceId);
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();

            Optional<ConfigEntity> existing = findExisting(layer, domain, key, userId, workspaceId);
            if (existing.isPresent()) {
                ConfigEntity entity = existing.get();
                String oldValue = entity.getConfigValue();
                entity.setConfigValue(value);
                entity.setUpdatedBy(changedBy);
                repo.save(entity);
                createAudit(entity, oldValue, value, changedBy, atomSource);
            } else {
                ConfigEntity entity = new ConfigEntity();
                entity.setLayer(layer);
                entity.setUserId("user".equals(layer) ? userId : null);
                entity.setWorkspaceId("workspace".equals(layer) ? workspaceId : null);
                entity.setDomain(domain);
                entity.setConfigKey(key);
                entity.setConfigValue(value);
                entity.setUpdatedBy(changedBy);
                repo.save(entity);
                createAudit(entity, null, value, changedBy, atomSource);
            }
        }
    }

    private Optional<ConfigEntity> findExisting(String layer, String domain, String key,
                                                UUID userId, UUID workspaceId) {
        return switch (layer) {
            case "instance" -> repo.findByLayerAndDomainAndConfigKey("instance", domain, key);
            case "workspace-default" -> repo.findByLayerAndDomainAndConfigKey("workspace-default", domain, key);
            case "user" -> repo.findByUserIdAndDomainAndConfigKey(userId, domain, key);
            case "workspace" -> repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key);
            default -> Optional.empty();
        };
    }

    /**
     * task-344 / D-1213: what one whole-key clear actually removed. The number is part of the
     * response on purpose — clearing a shared layer's {@code providerModelBindings} wipes EVERY
     * connection's binding on that layer, and "you just removed N bindings" has to be readable by
     * the caller (a UI confirmation cannot quote a value it never receives).
     */
    public record ClearedKey(String key, int entries) {}

    @Transactional
    public ClearedKey deleteKey(String layer, String domain, String configKey, String changedBy,
                                UUID userId, UUID workspaceId) {
        return deleteKeyInternal(layer, domain, configKey, changedBy, userId, workspaceId, false);
    }

    /**
     * PLAN-0556: unlock-with-clear path — the lock row is deleted first, so this
     * removal is allowed to skip the admin-lock guard.
     */
    @Transactional
    public void deleteInstanceKeyUnlocked(String domain, String configKey, String changedBy) {
        deleteKeyInternal("instance", domain, configKey, changedBy, null, null, true);
    }

    private ClearedKey deleteKeyInternal(String layer, String domain, String configKey, String changedBy,
                                        UUID userId, UUID workspaceId, boolean bypassAdminLock) {
        if (!bypassAdminLock && isAdminLocked(domain, configKey)) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_KEY_LOCKED",
                    "Config key is locked by an administrator: " + configKey
                            + "; reason: " + adminLockReasons(domain).get(configKey));
        }
        // task-183: DELETE is a write too — the workspace-default layer must refuse domains
        // outside its four writable domains *before* the template-specific checks below, so
        // context-templates/model-config answer the same 400 as a PUT would.
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !WORKSPACE_DEFAULT_WRITABLE_DOMAINS.contains(domain)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        String blockedReason = MODEL_CONFIG_DOMAIN.equals(domain) && TEMPLATE_KEYS.contains(configKey)
            ? BLOCKED_CLEAR_KEYS.get(configKey)
            : null;
        if (blockedReason != null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "API_REQUEST_TEMPLATE_REVISION_IMMUTABLE",
                    "Config key cannot be cleared: " + blockedReason
                            + "; use the dedicated template/binding writer");
        }
        if ("embedding".equals(domain) && !"profile".equals(configKey)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Embedding config only has the whole profile unit");
        }
        Optional<ConfigEntity> existing = findExisting(layer, domain, configKey, userId, workspaceId);
        if (existing.isEmpty()) {
            // Idempotent by contract (openapi.yaml:3216): clearing a key that is not there still
            // answers 200, with an explicit zero instead of a silently missing field.
            return new ClearedKey(configKey, 0);
        }
        ConfigEntity entity = existing.get();
        int entries = clearedEntries(entity.getConfigValue());
        createAudit(entity, entity.getConfigValue(), null, changedBy);
        repo.delete(entity);
        publishLoggingChanged(domain, layer);
        return new ClearedKey(configKey, entries);
    }

    /**
     * task-344: top-level entry count of the value a whole-key clear is about to remove.
     * {@code providerModelBindings} counts connection bindings, {@code connectionDefaultTemplates}
     * counts per-connection defaults; an unparsable or blank value counts as 0 (the row is still
     * deleted — the count only ever reports what was readable).
     */
    private int clearedEntries(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = objectMapper.readTree(value);
            if (node.isObject() || node.isArray()) {
                return node.size();
            }
            return 1;
        } catch (JsonProcessingException malformed) {
            return 0;
        }
    }

    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId);
    }

    /**
     * task-309: the ruling's only sanctioned consumer shape — "the most recent N rows for one
     * config". Unbounded reads of this table are exactly what a "no readers" table invites.
     */
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId,
                org.springframework.data.domain.PageRequest.of(0, bounded));
    }

    // ------------------------------------------------------------------
    // Import / export (management plane, instance layer)
    // ------------------------------------------------------------------

    @Transactional
    public void importJsoncFromClasspath(String classpath, String layer, UUID userId, UUID workspaceId) {
        try {
            ClassPathResource resource = new ClassPathResource(classpath);
            if (!resource.exists()) {
                log.warn("JSONC file not found: {}", classpath);
                return;
            }
            try (InputStream is = resource.getInputStream()) {
                String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                JsonNode root = objectMapper.readTree(stripJsoncComments(content));
                ImportReport report = importJsoncNode(root, layer, userId, workspaceId, "import");
                if (!report.warnings().isEmpty()) {
                    log.warn("Config import warnings from {}: {}", classpath, report.warnings());
                }
            }
        } catch (IOException e) {
            log.error("Failed to import JSONC from {}: {}", classpath, e.getMessage(), e);
        }
    }

    /** PLAN-0307 T2.21: import outcome (credentials are never restored). */
    public record ImportReport(int imported, int skipped, List<String> warnings) {}

    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId) {
        return importJsonc(jsoncContent, layer, userId, workspaceId, "import");
    }

    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId,
                                    String changedBy) {
        String stripped = stripJsoncComments(jsoncContent);
        try {
            JsonNode root = objectMapper.readTree(stripped);
            return importJsoncNode(root, layer, userId, workspaceId, changedBy);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSONC content: " + e.getMessage(), e);
        }
    }

    public Optional<Map<String, String>> importDomainEntries(String jsoncContent, String domain) {
        String stripped = stripJsoncComments(jsoncContent);
        try {
            JsonNode root = objectMapper.readTree(stripped);
            JsonNode domainNode = root == null ? null : root.get(domain);
            if (domainNode == null) {
                return Optional.empty();
            }
            if (!domainNode.isObject()) {
                throw new IllegalArgumentException("Imported config domain must be an object: " + domain);
            }
            return Optional.of(configEntries(domainNode));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSONC content: " + e.getMessage(), e);
        }
    }

    private ImportReport importJsoncNode(JsonNode root, String layer, UUID userId, UUID workspaceId,
                                         String changedBy) {
        int imported = 0;
        int skipped = 0;
        List<String> warnings = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String domain = entry.getKey();
            JsonNode domainNode = entry.getValue();
            if ("provider-connections".equals(domain)) {
                // PLAN-0307 T2.21 (decision #37): never restore credentials on
                // import — owner/workspace ids are not portable across instances.
                if (domainNode.isArray() && !domainNode.isEmpty()) {
                    skipped += domainNode.size();
                    warnings.add("provider-connections: " + domainNode.size()
                        + " credential(s) skipped - imports never restore credentials; "
                        + "rebuild them via the provider connections API/UI");
                }
                continue;
            }
            if (domainNode.isObject()) {
                Map<String, String> entries = configEntries(domainNode);
                int before = entries.size();
                Set<String> envLocked = envOverriddenKeys(domain);
                if (!envLocked.isEmpty()) {
                    entries.keySet().removeIf(envLocked::contains);
                }
                int removed = before - entries.size();
                if (removed > 0) {
                    skipped += removed;
                    warnings.add(domain + ": " + removed + " env-locked key(s) skipped");
                }
                // PLAN-0556: an admin lock is not bypassed by import either.
                Set<String> adminLocked = adminLockReasons(domain).keySet();
                if (!adminLocked.isEmpty()) {
                    int lockedBefore = entries.size();
                    entries.keySet().removeIf(adminLocked::contains);
                    int lockedSkipped = lockedBefore - entries.size();
                    if (lockedSkipped > 0) {
                        skipped += lockedSkipped;
                        warnings.add(domain + ": " + lockedSkipped + " admin-locked key(s) skipped");
                    }
                }
                if (!entries.isEmpty()) {
                    putLayer(layer, domain, entries, changedBy, userId, workspaceId);
                    imported += entries.size();
                }
            }
        }
        return new ImportReport(imported, skipped, warnings);
    }

    private static Map<String, String> configEntries(JsonNode domainNode) {
        Map<String, String> entries = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = domainNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            // PLAN-0307 T2.17: nested values round-trip as JSON text, not empty scalars.
            JsonNode valueNode = field.getValue();
            String value = valueNode.isNull()
                ? ""
                : (valueNode.isContainerNode() ? valueNode.toString() : valueNode.asText());
            entries.put(field.getKey(), value);
        }
        return entries;
    }

    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId) {
        return exportJsonc(layer, userId, workspaceId, true);
    }

    /**
     * PLAN-0307 T2.21/T2.25: export = config KV (never key columns) + provider
     * connection metadata; `includeSecrets=false` additionally drops plaintext
     * credentials (ciphertext and key version are never exported either way).
     */
    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId, boolean includeSecrets) {
        List<ConfigEntity> configs = new ArrayList<>();
        if ("instance".equals(layer)) {
            for (String domain : DOMAINS) {
                configs.addAll(rowsForLayer(layer, domain, null, null));
            }
        } else {
            for (String domain : DOMAINS) {
                configs.addAll(rowsForLayer(layer, domain, userId, workspaceId));
            }
        }
        Map<String, Map<String, String>> byDomain = new LinkedHashMap<>();
        for (ConfigEntity c : configs) {
            byDomain.computeIfAbsent(c.getDomain(), k -> new LinkedHashMap<>())
                .put(c.getConfigKey(), c.getConfigValue());
        }
        try {
            ObjectNode root = objectMapper.createObjectNode();
            for (Map.Entry<String, Map<String, String>> domainEntry : byDomain.entrySet()) {
                ObjectNode domainNode = root.putObject(domainEntry.getKey());
                domainEntry.getValue().forEach(domainNode::put);
            }
            List<ProviderConnectionService.ConfigExportView> connections =
                    providerConnectionService.listForConfigExport(includeSecrets);
            if (!connections.isEmpty()) {
                ArrayNode connectionNodes = objectMapper.createArrayNode();
                for (ProviderConnectionService.ConfigExportView connection : connections) {
                    ObjectNode node = objectMapper.createObjectNode();
                    node.put("providerId", connection.providerId());
                    node.put("label", connection.label());
                    node.put("ownerType", connection.ownerType());
                    node.put("ownerId", connection.ownerId());
                    if (connection.baseUrl() != null) {
                        node.put("baseUrl", connection.baseUrl());
                    }
                    node.put("status", connection.status());
                    node.put("enabled", connection.enabled());
                    node.put("modelDiscovery", connection.modelDiscovery());
                    if (connection.manualModels() != null) {
                        node.set("manualModels", objectMapper.readTree(connection.manualModels()));
                    }
                    if (includeSecrets && connection.apiKey() != null) {
                        node.put("apiKey", connection.apiKey());
                    }
                    connectionNodes.add(node);
                }
                root.set("provider-connections", connectionNodes);
            }
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize export", e);
        }
    }

    /** PLAN-0307 T2.25: connection count for the export audit record. */
    public long countProviderConnections() {
        return providerConnectionService.countForConfigExport();
    }

    private void createAudit(ConfigEntity entity, String oldValue,
            String newValue, String changedBy) {
        createAudit(entity, oldValue, newValue, changedBy, null);
    }

    /**
     * task-309 (user ruling b): the allow-side record — grant source + who + before/after digest.
     *
     * <p>Four deliberate choices (not defaults — read them before editing this method):</p>
     * <ol>
     *   <li><b>Same transaction as the write.</b> Called inside the caller's transaction, so an
     *       audit failure rolls the business write back: a config write never commits without its row.</li>
     *   <li><b>No swallow-and-continue.</b> Never wrap this in a {@code try/catch} that logs and
     *       returns — that is how a gate stays green after its guarantee is gone.</li>
     *   <li><b>If a future ruling wants "audit must not block the write"</b>, it must arrive with an
     *       observable signal (WARN + counter/event) and the choice must be marked deliberate here.</li>
     *   <li><b>The rejection side stays WARN/JSONL</b> ({@code task-248}); it is not moved into this
     *       table by this change.</li>
     * </ol>
     */
    private void createAudit(ConfigEntity entity, String oldValue,
                             String newValue, String changedBy, String atomSource) {
        ConfigAuditEntity audit = new ConfigAuditEntity();
        audit.setConfigId(entity.getId().toString());
        audit.setLayer(entity.getLayer());
        audit.setDomain(entity.getDomain());
        audit.setConfigKey(entity.getConfigKey());
        audit.setOldValue(auditValue(entity, oldValue));
        audit.setNewValue(auditValue(entity, newValue));
        audit.setChangedBy(changedBy);
        audit.setAtomSource(atomSource);
        auditRepo.save(audit);
    }

    private String auditValue(ConfigEntity entity, String value) {
        if ("context-templates".equals(entity.getDomain())
                || (MODEL_CONFIG_DOMAIN.equals(entity.getDomain())
                    && TEMPLATE_KEYS.contains(entity.getConfigKey()))) {
            if (value == null || value.isBlank()) {
                return "missing";
            }
            return "present:" + sha256(value);
        }
        if (!"model-config".equals(entity.getDomain())
                || !isProviderSecretKey(entity.getConfigKey())) {
            return value;
        }
        if (value == null || value.isBlank()) {
            return "missing";
        }
        return "present:" + sha256(value);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * D-1438 (task-48): {@code agent-config.defaultParticipants} — the roster a <b>new</b>
     * workspace-less (independent) session starts with. The shape lives in
     * {@code config-schemas/agent-config.json}; the two rules JSON Schema cannot express per entry
     * kind are enforced here, on the same write path as {@link #validateBySchema}:
     *
     * <ul>
     *   <li>an {@code AGENT} entry is accepted at <b>every layer that can carry the domain</b>
     *       (task-932, D-1438 superseded). What is written here is a <b>default template</b>, not a
     *       global assignment: a set is never read through at decision time, it is <b>materialized</b>
     *       into the object being created — {@code WorkspaceService} copies it into that workspace's
     *       own {@code workspace_agents} rows, {@code WorkspacelessDefaultRoster} copies it into that
     *       session's own participant rows. Both snapshots are the local source of truth afterwards
     *       (each can be removed or extended on that one object), and a later edit to the upper layer
     *       never rewrites an existing workspace or session. The old "one agent would be named for
     *       every user" objection assumed a read-through default; under materialization it does not
     *       hold. The principal still has to exist and be enabled when the copy is taken — that is
     *       checked by the creation path (skipped with a WARN), not here;</li>
     *   <li>a {@code HUMAN} entry may not default to {@code to}: TO accepts AGENT participants
     *       only (400 INVALID_REQUEST — PLAN-0665 Q3 / D-1438), so that default could never be
     *       honoured. {@code cc} / {@code mention_only} stay legal.</li>
     * </ul>
     *
     * <p>A stale or disabled principal is deliberately <b>not</b> rejected here: the creation path
     * skips it with a WARN — a default must never block creating a session or a workspace.</p>
     */
    private void validateDefaultParticipants(String layer, Map<String, String> entries) {
        String raw = entries.get("defaultParticipants");
        if (raw == null || raw.isBlank()) {
            return;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(raw);
        } catch (JsonProcessingException invalidJson) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array", invalidJson);
        }
        if (!parsed.isArray()) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array");
        }
        for (JsonNode entry : parsed) {
            String kind = entry.path("principalKind").asText("");
            String principalId = entry.path("principalId").asText("");
            if (com.cc01cc.p.xihe.cp.entity.SessionParticipant.KIND_HUMAN.equals(kind)
                    && defaultsToTo(entry)) {
                throw new IllegalArgumentException(
                        "a HUMAN defaultParticipant cannot default to 'to' (a HUMAN target is a "
                                + "notification, never a responder, so defaulting every message to it "
                                + "would only fan out noise; D-1438, task-65 kept this domain "
                                + "prohibition); use 'cc' or 'mention_only': " + principalId);
            }
        }
    }

    private static boolean defaultsToTo(JsonNode entry) {
        JsonNode delivery = entry.path("deliveryDefaults");
        if (!delivery.isArray()) {
            return false;
        }
        for (JsonNode item : delivery) {
            if ("to".equals(item.asText())) {
                return true;
            }
        }
        return false;
    }

    private List<String> validateBySchema(String domain, Map<String, String> entries) {
        if (!DOMAINS.contains(domain)) {
            return List.of("Unsupported domain: " + domain);
        }
        if (!schemaValidator.hasSchema(domain)) {
            return List.of();
        }
        // PLAN-0307 T2.17: structured values are stored as JSON text (decision
        // #24 storage contract). Container text must be parsed before schema
        // validation so nested domains (model-config) validate as shapes
        // rather than strings; scalar text stays a string.
        Map<String, Object> raw = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String value = entry.getValue();
            String trimmed = value == null ? "" : value.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                try {
                    raw.put(entry.getKey(), objectMapper.readTree(trimmed));
                } catch (JsonProcessingException e) {
                    return List.of(entry.getKey() + " is not valid JSON");
                }
            } else {
                raw.put(entry.getKey(), value);
            }
        }
        JsonNode body = objectMapper.convertValue(raw, JsonNode.class);
        return schemaValidator.validate(domain, body);
    }
}
