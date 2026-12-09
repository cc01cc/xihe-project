import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { request } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import { isMaskedFieldKey } from "@/components/settings/configDraft";
import type { components } from "@/types/generated/openapi";
import {
    runtimeSessionConfigValues,
    type SessionConfigSnapshotView,
} from "@/lib/sessionConfigEditor";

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

type ConfigSummaryGroupId = "model" | "context" | "run" | "other";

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
            key.startsWith("model-config.defaults."),
    },
    {
        id: "run",
        labelKey: "sessionSettings.configSnapshotGroupRun",
        includes: (key) => key.startsWith("agent-config."),
    },
    {
        id: "other",
        labelKey: "sessionSettings.configSnapshotGroupOther",
        includes: () => true,
    },
];

const CONFIG_FIELD_LABEL_KEYS: Record<string, string> = {
    "agent-config.budgetAccounting": "sessionSettings.configFieldBudgetAccounting",
    "agent-config.loopExemptTools": "sessionSettings.configFieldLoopExemptTools",
    "agent-config.providerRequestFingerprintEnabled": "settings.fieldProviderRequestFingerprint",
    "agent-config.runMaxElapsedSeconds": "settings.fieldRunMaxElapsedSeconds",
    "agent-config.runMaxElapsedSecondsCeiling": "settings.fieldRunMaxElapsedSecondsCeiling",
    "agent-config.runMaxTokens": "settings.fieldRunMaxTokens",
    "agent-config.runMaxTokensCeiling": "settings.fieldRunMaxTokensCeiling",
    "agent-config.runMaxTurns": "settings.fieldRunMaxTurns",
    "agent-config.runMaxTurnsCeiling": "settings.fieldRunMaxTurnsCeiling",
    "agent-config.useSupervisor": "settings.fieldUseSupervisor",
    "model-config.defaults": "sessionSettings.configFieldContextPolicy",
    "model-config.modelParams": "sessionSettings.configFieldModelParams",
    "model-config.models": "settings.fieldCompactionModels",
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
        Object.entries(runtimeSessionConfigValues(snapshot.value?.values ?? {}))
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
