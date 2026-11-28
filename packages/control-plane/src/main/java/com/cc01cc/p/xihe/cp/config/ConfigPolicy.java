package com.cc01cc.p.xihe.cp.config;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Static configuration policy: domain/key sets, read/write/scope predicates and code defaults.
 *
 * <p>No Spring dependency and no I/O. {@link ConfigService} keeps the public API surface while
 * this class owns the tables and the pure decisions over them.</p>
 */
public final class ConfigPolicy {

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
    static final Set<String> EXPLICIT_ONLY_DOMAINS = Set.of(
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
    static final Map<String, Set<String>> EXPLICIT_ONLY_KEYS = Map.of(
        "context-templates", Set.of("templates", "defaultTemplate", "userDefault", "providerModelDefaults"));

    /** Whole-unit domains edited by dedicated panels, not the generic Instance rows. */
    static final Set<String> INSTANCE_DEDICATED_DOMAINS = Set.of(
        "model-config", "embedding", "context-templates", "pricing");

    static final Set<String> USER_WRITABLE_DOMAINS = Set.of(
        "model-config", "embedding", "rag",
          "agent-config", "agent-profile", "user-preference", "context-templates");

    /**
     * The workspace layer's writable set (5 domains after D-1122 49A / PLAN-0766 T2.4):
     * the four behavior domains plus {@code context-templates}, which predates the generic
     * config API and keeps its own dedicated template surface. The four model domains
     * (model-config, model-config, embedding, rag) left the workspace layer with T2.4 —
     * they stay writable at the instance and user layers, and readable merged-effective.
     */
    static final Set<String> WORKSPACE_WRITABLE_DOMAINS = Set.of(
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
    static final Set<String> WORKSPACE_DEFAULT_WRITABLE_DOMAINS =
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
    static final Map<String, String> BLOCKED_CLEAR_KEYS = Map.of(
        "templates",
        "published template revisions are immutable and a whole-row clear would erase their history");

    /** Decision #17: instructions is instance-level behaviour, never user/workspace writable. */
    static final Map<String, Set<String>> INSTANCE_ONLY_KEYS = Map.of(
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
    static final Set<String> INSTANCE_ONLY_DOMAINS = Set.of("pricing");

    /**
     * task-167 (DSD-1519 R1): code defaults for the **merged read face only**.
     *
     * <p>Why not {@link #CODE_DEFAULTS}: that map is merged inside {@link ConfigService#effective} and
     * {@link ConfigService#resolve}, so every execution reader would see it —
     * {@code ChatController.resolveMaxInputTokens} would stop answering null, the Agent per-run
     * snapshot ({@code AGENT_RUN_OVERRIDE_DOMAINS}) would gain a defaults document, and
     * {@code DbPolicyContextProvider} would see {@code mode=manual} instead of nothing. This map is
     * read by {@link ConfigService#resolveDomainWithReadFaceDefaults} and by {@link ConfigService#meta}
     * only, so {@code effective()} / {@code resolve()} / {@code /internal/v1/config/effective} are untouched.</p>
     *
     * <p>Every value below is the fallback the execution code itself applies when the key is
     * absent (per-key evidence lives in
     * {@code internal/A03-xihe/evidence/2026-11-21-config-effective-defaults} and
     * {@code internal/A03-xihe/evidence/2026-11-28-context-policy-defaults}). Keys without
     * such a fallback stay absent on purpose: the read face must keep answering "no effective
     * value" rather than invent one.</p>
     */
    static final Map<String, Map<String, String>> READ_FACE_DEFAULTS = Map.of(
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
    static final Map<String, Map<String, String>> CODE_DEFAULTS = Map.of(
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

    private ConfigPolicy() {}

    /** PLAN-0554: explicit-layer template domains keep their read-only builtin access. */
    public static boolean isExplicitOnlyDomain(String domain) {
        return EXPLICIT_ONLY_DOMAINS.contains(domain);
    }

    /**
     * task-1411 批 A：来源算法是**键级**的，不是域级的。
     *
     * <p>同一域里可以并存两种来源语义；{@link ConfigService#meta} 的可见键集合与 provenance 都按这个判定。</p>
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

    static boolean isInstanceOnlyDomain(String domain) {
        return INSTANCE_ONLY_DOMAINS.contains(domain);
    }

    static boolean isInstanceDedicatedDomain(String domain) {
        return INSTANCE_DEDICATED_DOMAINS.contains(domain);
    }

    static boolean isUserWritableDomain(String domain) {
        return USER_WRITABLE_DOMAINS.contains(domain);
    }

    static boolean isWorkspaceWritableDomain(String domain) {
        return WORKSPACE_WRITABLE_DOMAINS.contains(domain);
    }

    static boolean isWorkspaceDefaultWritableDomain(String domain) {
        return WORKSPACE_DEFAULT_WRITABLE_DOMAINS.contains(domain);
    }

    /** Areas whose keys can hold an administrator lock at all. */
    static boolean isAdminLockApplicable(String domain) {
        return USER_WRITABLE_DOMAINS.contains(domain) || WORKSPACE_WRITABLE_DOMAINS.contains(domain);
    }

    static Set<String> instanceOnlyKeys(String domain) {
        return INSTANCE_ONLY_KEYS.getOrDefault(domain, Set.of());
    }

    static Map<String, String> codeDefaults(String domain) {
        return CODE_DEFAULTS.getOrDefault(domain, Map.of());
    }

    static String blockedClearReason(String key) {
        return BLOCKED_CLEAR_KEYS.get(key);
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

    static Map<String, String> withReadFaceDefaults(String domain, Map<String, String> execution) {
        Map<String, String> readFace = READ_FACE_DEFAULTS.getOrDefault(domain, Map.of());
        if (readFace.isEmpty()) {
            return execution;
        }
        Map<String, String> union = new LinkedHashMap<>(execution);
        readFace.forEach(union::putIfAbsent);
        return union;
    }

    static boolean isProviderSecretKey(String key) {
        String normalized = key.toLowerCase(java.util.Locale.ROOT);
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
}
