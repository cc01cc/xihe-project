import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { request } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import { isMaskedFieldKey } from "@/components/settings/configDraft";
import type { components } from "@/types/generated/openapi";
import type { SessionConfigSnapshotView } from "@/lib/sessionConfigEditor";

type SessionConfigSnapshotWire = components["schemas"]["SessionConfigSnapshot"] &
    SessionConfigSnapshotView;

const SOURCE_LABEL_KEYS: Record<string, string> = {
    instance: "sessionSettings.configSnapshotSourceInstance",
    user: "sessionSettings.configSnapshotSourceUser",
    "workspace-default": "sessionSettings.configSnapshotSourceWorkspaceDefault",
    workspace: "sessionSettings.configSnapshotSourceWorkspace",
    default: "sessionSettings.configSnapshotSourceDefault",
    env: "sessionSettings.configSnapshotSourceEnv",
    inherited: "sessionSettings.configSnapshotSourceInherited",
    session: "sessionSettings.configSnapshotSourceSession",
};

type ConfigSummaryGroupId = "model" | "context" | "permissions" | "approval" | "run" | "other";

const CONFIG_SUMMARY_GROUPS: ReadonlyArray<{
    id: ConfigSummaryGroupId;
    labelKey: string;
    includes: (key: string) => boolean;
}> = [
    {
        id: "model",
        labelKey: "sessionSettings.configSnapshotGroupModel",
        includes: (key) =>
            key.startsWith("model-config.") &&
            key !== "model-config.defaults" &&
            key !== "model-config.models" &&
            !key.startsWith("model-config.defaults."),
    },
    {
        id: "context",
        labelKey: "sessionSettings.configSnapshotGroupContext",
        includes: (key) =>
            key === "model-config.defaults" ||
            key === "model-config.models" ||
            key.startsWith("model-config.defaults.") ||
            key.startsWith("context-templates.") ||
            key.startsWith("embedding.") ||
            key.startsWith("rag."),
    },
    {
        id: "approval",
        labelKey: "sessionSettings.configSnapshotGroupApproval",
        includes: (key) => key.startsWith("approval-policy."),
    },
    {
        id: "permissions",
        labelKey: "sessionSettings.configSnapshotGroupPermissions",
        includes: (key) =>
            key === "mcp.toolAllowlist" ||
            (key.startsWith("agent-config.") &&
                !/^agent-config\.(run|loop|budgetAccounting|maxConcurrentRunsPerSession|wakeChainMaxDepth|toolOutputLimitBytes|systemToolTimeoutS)/.test(
                    key,
                )),
    },
    {
        id: "run",
        labelKey: "sessionSettings.configSnapshotGroupRun",
        includes: (key) => key.startsWith("job-policy.") || key.startsWith("agent-config."),
    },
    {
        id: "other",
        labelKey: "sessionSettings.configSnapshotGroupOther",
        includes: () => true,
    },
];

const CONFIG_FIELD_LABEL_KEYS: Record<string, string> = {
    "agent-config.defaultAgentPrincipalId": "sessionSettings.configFieldDefaultAgent",
    "agent-config.defaultParticipants": "sessionSettings.configFieldDefaultParticipants",
    "agent-config.delegationMaxCountCeiling": "sessionSettings.configFieldDelegationCountCeiling",
    "agent-config.delegationMaxDepthCeiling": "sessionSettings.configFieldDelegationDepthCeiling",
    "agent-config.budgetAccounting": "sessionSettings.configFieldBudgetAccounting",
    "agent-config.loopExemptTools": "sessionSettings.configFieldLoopExemptTools",
    "agent-config.maxConcurrentRunsPerSession": "sessionSettings.configFieldMaxConcurrentRuns",
    "agent-config.presets": "sessionSettings.configFieldAgentPresets",
    "agent-config.providerRequestFingerprintEnabled": "settings.fieldProviderRequestFingerprint",
    "agent-config.runMaxElapsedSeconds": "settings.fieldRunMaxElapsedSeconds",
    "agent-config.runMaxElapsedSecondsCeiling": "settings.fieldRunMaxElapsedSecondsCeiling",
    "agent-config.runMaxTokens": "settings.fieldRunMaxTokens",
    "agent-config.runMaxTokensCeiling": "settings.fieldRunMaxTokensCeiling",
    "agent-config.runMaxTurns": "settings.fieldRunMaxTurns",
    "agent-config.runMaxTurnsCeiling": "settings.fieldRunMaxTurnsCeiling",
    "agent-config.systemToolTimeoutS": "settings.fieldSystemToolTimeout",
    "agent-config.templates": "sessionSettings.configFieldAgentTemplates",
    "agent-config.toolOutputLimitBytes": "settings.fieldToolOutputLimit",
    "agent-config.useRegistry": "settings.fieldUseRegistry",
    "agent-config.useSupervisor": "settings.fieldUseSupervisor",
    "agent-config.wakeChainMaxDepth": "sessionSettings.configFieldWakeChainDepth",
    "agent-config.workersDir": "settings.fieldWorkersDir",
    "agent-profile.userName": "settings.fieldUserName",
    "approval-policy.askActionClasses": "settings.fieldApprovalAskActionClasses",
    "approval-policy.mode": "settings.fieldApprovalMode",
    "context-templates.defaultTemplate": "sessionSettings.configFieldDefaultTemplate",
    "context-templates.providerModelDefaults": "sessionSettings.configFieldProviderModelDefaults",
    "context-templates.templates": "sessionSettings.configFieldContextTemplates",
    "context-templates.userDefault": "sessionSettings.configFieldUserDefaultTemplate",
    "embedding.profile": "sessionSettings.configFieldEmbeddingProfile",
    "job-policy.defaultTimeoutSecs": "settings.fieldDefaultTimeoutSecs",
    "job-policy.maxTimeoutSecs": "settings.fieldMaxTimeoutSecs",
    "logging.centralTelemetryEnabled": "settings.fieldCentralTelemetryEnabled",
    "logging.levelAgent": "settings.fieldLevelAgent",
    "logging.levelCp": "settings.fieldLevelCp",
    "logging.levelRuntime": "settings.fieldLevelRuntime",
    "logging.levelUi": "settings.fieldLevelUi",
    "logging.logLevel": "settings.fieldLogLevel",
    "mcp.toolAllowlist": "sessionSettings.configFieldMcpToolAllowlist",
    "model-config.connectionDefaultTemplates":
        "sessionSettings.configFieldConnectionDefaultTemplates",
    "model-config.defaults": "sessionSettings.configFieldContextPolicy",
    "model-config.imageProfile": "sessionSettings.configFieldImageProfile",
    "model-config.imageProvider": "sessionSettings.configFieldImageProvider",
    "model-config.modelParams": "sessionSettings.configFieldModelParams",
    "model-config.models": "settings.fieldCompactionModels",
    "model-config.profile": "sessionSettings.configFieldDefaultModel",
    "model-config.providerModelBindings": "sessionSettings.configFieldProviderModelBindings",
    "model-config.templates": "sessionSettings.configFieldModelTemplates",
    "pricing.models": "sessionSettings.configFieldPricingModels",
    "rag.chunkOverlap": "settings.fieldChunkOverlap",
    "rag.chunkSize": "settings.fieldChunkSize",
    "rag.minScore": "settings.fieldMinScore",
    "rag.topK": "settings.fieldTopK",
    "user-preference.language": "settings.language",
    "user-preference.layout.global": "sessionSettings.configFieldGlobalLayout",
    "user-preference.theme": "settings.fieldTheme",
};

interface ConfigSummaryEntry {
    key: string;
    label: string;
    value: string;
    src: string;
    clamped: boolean;
    clampedFrom: string | null;
}

interface ConfigSummaryGroup {
    id: ConfigSummaryGroupId;
    label: string;
    overrides: ConfigSummaryEntry[];
    inherited: ConfigSummaryEntry[];
}

export function useSessionConfigSnapshot() {
    const { t, te } = useI18n();
    const snapshot = ref<SessionConfigSnapshotWire | null>(null);
    const snapshotLoading = ref(false);
    const snapshotError = ref("");
    const advancedOpen = ref(false);
    const snapshotEntries = computed(() =>
        Object.entries(snapshot.value?.values ?? {})
            .map(([key, value]) => ({ key, value }))
            .sort((left, right) => left.key.localeCompare(right.key)),
    );

    function configSummaryGroupId(key: string): ConfigSummaryGroupId {
        return CONFIG_SUMMARY_GROUPS.find((group) => group.includes(key))?.id ?? ("other" as const);
    }

    function humanizeConfigLeaf(key: string): string {
        const leaf = key.split(".").slice(1).join(".");
        const words = leaf
            .replace(/[._-]+/g, " ")
            .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
            .trim();
        if (!words) return t("sessionSettings.configSnapshotUnknownField");
        return words.replace(/\b[a-z]/g, (letter) => letter.toUpperCase());
    }

    function configFieldLabel(key: string): string {
        const explicit = CONFIG_FIELD_LABEL_KEYS[key];
        if (explicit) return t(explicit);
        const contextLeaf = key.match(/^model-config\.defaults\.(.+)$/)?.[1];
        if (contextLeaf) {
            const contextKey = `settings.ctx.${contextLeaf}`;
            if (te(contextKey)) return t(contextKey);
        }
        return `${t("sessionSettings.configSnapshotUnknownField")} · ${humanizeConfigLeaf(key)}`;
    }

    function sourceLabel(src: string): string {
        const key = SOURCE_LABEL_KEYS[src];
        return key ? t(key) : src;
    }

    function displayValue(key: string, value: string): string {
        if (!value) return t("sessionSettings.configSnapshotEmptyValue");
        if (!isMaskedFieldKey(key)) return value;
        return value.length > 8 ? `${value.slice(0, 3)}****${value.slice(-4)}` : "****";
    }

    function summaryValue(key: string, value: string): string {
        if (!value) return t("sessionSettings.configSnapshotEmptyValue");
        if (isMaskedFieldKey(key)) return displayValue(key, value);
        const trimmed = value.trim();
        if (trimmed === "true") return t("sessionSettings.configSnapshotEnabled");
        if (trimmed === "false") return t("sessionSettings.configSnapshotDisabled");
        if (key === "approval-policy.mode") {
            if (trimmed === "manual") return t("settings.approvalModeManual");
            if (trimmed === "auto") return t("settings.approvalModeAuto");
        }
        if (key === "user-preference.theme") {
            const themeKey = `settings.${trimmed}`;
            if (["light", "dark", "system"].includes(trimmed) && te(themeKey)) return t(themeKey);
        }
        if (key === "model-config.defaults.summaryProvider") {
            if (trimmed === "llm") return t("settings.ctxSummaryProviderLlm");
            if (trimmed === "rule") return t("settings.ctxSummaryProviderRule");
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                const parsed: unknown = JSON.parse(trimmed);
                if (Array.isArray(parsed)) {
                    return t("sessionSettings.configSnapshotArrayCount", { count: parsed.length });
                }
                if (parsed && typeof parsed === "object") {
                    const record = parsed as Record<string, unknown>;
                    const providerId =
                        typeof record.providerId === "string" ? record.providerId : "";
                    const model = typeof record.model === "string" ? record.model : "";
                    if (providerId && model) return `${providerId} / ${model}`;
                    return t("sessionSettings.configSnapshotObjectCount", {
                        count: Object.keys(record).length,
                    });
                }
            } catch {
                return value;
            }
        }
        return value;
    }

    const configSummaryGroups = computed<ConfigSummaryGroup[]>(() => {
        const grouped = new Map<ConfigSummaryGroupId, ConfigSummaryEntry[]>();
        for (const group of CONFIG_SUMMARY_GROUPS) grouped.set(group.id, []);
        for (const entry of snapshotEntries.value) {
            grouped.get(configSummaryGroupId(entry.key))?.push({
                key: entry.key,
                label: configFieldLabel(entry.key),
                value: summaryValue(entry.key, entry.value.v),
                src: entry.value.src,
                clamped: entry.value.clamped,
                clampedFrom: entry.value.clampedFrom ?? null,
            });
        }
        return CONFIG_SUMMARY_GROUPS.flatMap((group) => {
            const rows = grouped.get(group.id) ?? [];
            const overrides = rows.filter((row) => row.src === "session");
            const inherited = rows.filter((row) => row.src !== "session");
            if (rows.length === 0) return [];
            return [{ id: group.id, label: t(group.labelKey), overrides, inherited }];
        });
    });

    const overrideCount = computed(() =>
        configSummaryGroups.value.reduce((sum, group) => sum + group.overrides.length, 0),
    );
    const inheritedCount = computed(() =>
        configSummaryGroups.value.reduce((sum, group) => sum + group.inherited.length, 0),
    );

    async function loadSnapshot(sessionId: string | null): Promise<void> {
        snapshot.value = null;
        snapshotError.value = "";
        advancedOpen.value = false;
        if (!sessionId) return;
        snapshotLoading.value = true;
        try {
            snapshot.value = await request<SessionConfigSnapshotWire>(
                `/sessions/${sessionId}/config`,
            );
        } catch (cause) {
            snapshotError.value = presentCauseError(
                t,
                cause,
                t("sessionSettings.configSnapshotReadFailed"),
            ).copy;
        } finally {
            snapshotLoading.value = false;
        }
    }

    return {
        snapshot,
        snapshotLoading,
        snapshotError,
        advancedOpen,
        snapshotEntries,
        configSummaryGroups,
        overrideCount,
        inheritedCount,
        sourceLabel,
        displayValue,
        loadSnapshot,
    };
}
