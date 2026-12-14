<script setup lang="ts">
import { computed, onMounted, reactive, ref, useId, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Info, Plus } from "@lucide/vue";
import { toast } from "vue-sonner";
import { useRouter } from "vue-router";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
    listMcpBudgetCaps,
    putMcpBudgetCap,
    getMcpBudgetSnapshot,
    type McpBudgetCap,
    type McpBudgetSnapshotLayer,
    type McpBudgetScopeKind,
} from "./McpBudgetApi";
import { presentCauseError } from "../../../lib/errorMessages";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";

/**
 * One budget surface, mounted at three layers.
 *
 * <p>The layer is an explicit prop instead of a second local state. Instance, workspace and
 * session are writable through their layer-specific guards; run is never a user-editable
 * layer, so run is shown as derived-only and never gets a write control.</p>
 *
 * <p>`maxTokens` is deliberately absent from the form. The contract refuses it because MCP
 * responses carry no token usage; hiding the field while explaining why is the honest UI.</p>
 */
const props = withDefaults(
    defineProps<{
        layer: "instance" | "workspace" | "session";
        workspaceId?: string;
        sessionId?: string;
        /** Fixed server name (session entry); when absent the form offers an editable name. */
        serverName?: string;
        /** Caller-supplied server list; avoids instantiating the MCP server CRUD view. */
        serverNames?: string[];
        /** Whether the caller may write this layer according to the layer's CP guard. */
        canManage?: boolean;
        /** The workspace's own MCP budget view needs the workspace admin capability. */
        workspaceAdmin?: boolean;
    }>(),
    {
        workspaceId: "",
        sessionId: "",
        serverName: "",
        serverNames: () => [],
        canManage: false,
        workspaceAdmin: false,
    },
);

const t = useT();
const runtimeT = useRuntimeT();
const router = useRouter();
const serverNamesListId = `mcp-budget-server-names-${useId()}`;

const scopeKind = computed<McpBudgetScopeKind | null>(() => {
    if (props.layer === "instance") return "instance";
    if (props.layer === "workspace") return props.workspaceId ? "workspace" : null;
    if (props.layer === "session") return props.sessionId ? "session" : null;
    return null;
});
const scopeId = computed(() =>
    scopeKind.value === "workspace" ? props.workspaceId : props.sessionId,
);
const scopeLabel = computed(() => {
    if (props.layer === "instance") return t("settings.instanceResources.mcpBudget.scopeInstance");
    if (props.layer === "workspace")
        return t("settings.instanceResources.mcpBudget.scopeWorkspace");
    return t("settings.instanceResources.mcpBudget.scopeSession");
});
const loadEnabled = computed(() => scopeKind.value !== null);
const showCapList = computed(() => loadEnabled.value);
/**
 * The budget controller gates layers by the same atoms as the rest of the MCP surface:
 * instance `cap:instance:admin`; workspace owner/admin or WRITE_WORKSPACE_CONTENT; session
 * owner or MANAGE_SESSION_CONFIG. The caller passes the layer it can prove, so this panel
 * never lifts "manage members" into a budget-write grant.
 */
const canWrite = computed(() => {
    if (props.layer === "instance") return props.canManage;
    if (props.layer === "workspace") return props.workspaceAdmin;
    return props.canManage;
});

const caps = ref<McpBudgetCap[]>([]);
const snapshots = ref<Record<string, McpBudgetSnapshotLayer | undefined>>({});
const visibleCaps = computed(() => {
    const rows = new Map(caps.value.map((cap) => [cap.serverName, cap]));
    if (scopeKind.value && scopeKind.value !== "run") {
        for (const serverName of props.serverNames) {
            if (!rows.has(serverName)) {
                rows.set(serverName, {
                    scopeKind: scopeKind.value,
                    scopeId: scopeId.value,
                    serverName,
                    maxCalls: null,
                    maxBytes: null,
                    softPct: 80,
                    matchedLiveServer: true,
                });
            }
        }
    }
    return [...rows.values()].sort((left, right) =>
        left.serverName.localeCompare(right.serverName),
    );
});
const loading = ref(false);
const loadCause = ref<unknown>(null);
const saving = ref(false);
const inputCause = ref<string | null>(null);

interface DraftRow {
    serverName: string;
    maxCalls: string | number;
    maxBytes: string | number;
    softPct: string | number;
    period: "day" | "month";
    depthLimit: string | number;
    runFanoutLimit: string | number;
}

const draft = reactive<DraftRow>({
    serverName: "",
    maxCalls: "",
    maxBytes: "",
    softPct: "80",
    period: "month",
    depthLimit: "8",
    runFanoutLimit: "8",
});

const effectiveServerName = computed(() => (props.serverName || draft.serverName).trim());

/**
 * 七个受控输入全部走共享校验器。
 *
 * <p>`serverName` 校验的是**生效值**（固定服务名时输入被 disabled，`draft.serverName` 是空串，
 * 直接判空会把只读态误判成非法）。数值档位（`type="number"`）的 `v-model` 原值可能是 number，
 * 校验器只吃字符串，所以用 `String(...)` 传值；提交逻辑仍按原类型解析，长度/范围的档位语义
 * （`maxCalls`/`maxBytes` 留空 = 不设限，`softPct` 留空 = 80）保持不变。</p>
 */
const tried = ref(false);
const serverNameValidation = computed(() =>
    validateField("text.required.short", effectiveServerName.value, { touched: tried.value }),
);
const softPctValidation = computed(() =>
    validateField("number.integer.optional", String(draft.softPct ?? ""), { touched: tried.value }),
);
const maxCallsValidation = computed(() =>
    validateField("number.integer.optional", String(draft.maxCalls ?? ""), {
        touched: tried.value,
    }),
);
const maxBytesValidation = computed(() =>
    validateField("number.integer.optional", String(draft.maxBytes ?? ""), {
        touched: tried.value,
    }),
);
const periodValidation = computed(() =>
    validateField("select.required", String(draft.period ?? ""), { touched: tried.value }),
);
const depthLimitValidation = computed(() =>
    validateField("number.integer.optional", String(draft.depthLimit ?? ""), {
        touched: tried.value,
    }),
);
const runFanoutLimitValidation = computed(() =>
    validateField("number.integer.optional", String(draft.runFanoutLimit ?? ""), {
        touched: tried.value,
    }),
);
/**
 * 数值/选择档位只要有一项非法就禁用提交。服务名缺席不在这里判：空表单是「还没填」而不是
 * 「填错」，既有语义是按钮保持可点、点了才提示必填（`save()` 里用 `serverNameValidation` 拦）。
 */
const submitDisabled = computed(
    () =>
        softPctValidation.value.submitDisabled ||
        maxCallsValidation.value.submitDisabled ||
        maxBytesValidation.value.submitDisabled ||
        periodValidation.value.submitDisabled ||
        depthLimitValidation.value.submitDisabled ||
        runFanoutLimitValidation.value.submitDisabled,
);

const candidateServers = computed(() => {
    const known = new Set(caps.value.map((cap) => cap.serverName));
    return props.serverNames.filter((name) => !known.has(name));
});

function countOrNull(value: string | number): number | null {
    const trimmed = String(value).trim();
    if (trimmed.length === 0) return null;
    const parsed = Number(trimmed);
    if (!Number.isSafeInteger(parsed) || parsed < 0) throw new Error("invalid");
    return parsed;
}

function percentOrNull(value: string | number): number {
    const trimmed = String(value).trim();
    if (trimmed.length === 0) return 80;
    const parsed = Number(trimmed);
    if (!Number.isSafeInteger(parsed) || parsed < 0 || parsed > 100) throw new Error("invalid");
    return parsed;
}

async function load(): Promise<void> {
    loadCause.value = null;
    if (
        !loadEnabled.value ||
        scopeKind.value === null ||
        (scopeKind.value !== "instance" && scopeId.value.length === 0)
    ) {
        caps.value = [];
        return;
    }
    loading.value = true;
    try {
        caps.value = await listMcpBudgetCaps(
            scopeKind.value,
            scopeKind.value === "instance" ? undefined : scopeId.value,
        );
        snapshots.value = {};
        if (scopeKind.value !== null) {
            const results = await Promise.all(
                visibleCaps.value.map(async (cap) => {
                    try {
                        const snapshot = await getMcpBudgetSnapshot(
                            scopeKind.value as McpBudgetScopeKind,
                            scopeKind.value === "instance" ? undefined : scopeId.value,
                            cap.serverName,
                        );
                        const wanted = props.layer === "instance" ? "instance" : scopeKind.value;
                        return [
                            cap.serverName,
                            snapshot.layers.find((entry) => entry.kind === wanted),
                        ] as const;
                    } catch {
                        return [cap.serverName, undefined] as const;
                    }
                }),
            );
            snapshots.value = Object.fromEntries(results);
        }
    } catch (cause) {
        loadCause.value = cause;
        caps.value = [];
        logger.warn("Failed to load MCP budget caps", cause);
    } finally {
        loading.value = false;
    }
}

async function save(): Promise<void> {
    if (
        !loadEnabled.value ||
        scopeKind.value === null ||
        (scopeKind.value !== "instance" && scopeId.value.length === 0) ||
        saving.value
    ) {
        return;
    }
    tried.value = true;
    if (submitDisabled.value || serverNameValidation.value.submitDisabled) return;
    inputCause.value = null;
    let maxCalls: number | null, maxBytes: number | null, softPct: number;
    try {
        maxCalls = countOrNull(draft.maxCalls);
        maxBytes = countOrNull(draft.maxBytes);
        softPct = percentOrNull(draft.softPct);
        if (
            scopeKind.value === "instance" &&
            ((countOrNull(draft.depthLimit) ?? 8) < 1 ||
                (countOrNull(draft.runFanoutLimit) ?? 8) < 1)
        ) {
            throw new Error("invalid");
        }
    } catch {
        inputCause.value = t("settings.instanceResources.mcpBudget.invalidNumber");
        return;
    }
    const server = effectiveServerName.value;
    if (server.length === 0) {
        inputCause.value = t("settings.instanceResources.mcpBudget.serverRequired");
        return;
    }
    saving.value = true;
    try {
        const saved = await putMcpBudgetCap({
            scopeKind: scopeKind.value,
            ...(scopeKind.value === "instance" ? {} : { scopeId: scopeId.value }),
            serverName: server,
            maxCalls,
            maxBytes,
            softPct,
            ...(scopeKind.value === "instance"
                ? {
                      period: draft.period,
                      depthLimit: countOrNull(draft.depthLimit) ?? 8,
                      runFanoutLimit: countOrNull(draft.runFanoutLimit) ?? 8,
                  }
                : {}),
        });
        upsertCap(saved);
        // 保存成功后表单回到「未开始填写」：错误行不得继续挂着（tried 复位）。
        tried.value = false;
        draft.serverName = "";
        draft.maxCalls = "";
        draft.maxBytes = "";
        draft.softPct = "80";
        draft.period = "month";
        draft.depthLimit = "8";
        draft.runFanoutLimit = "8";
        toast.success(t("settings.instanceResources.mcpBudget.saved"));
    } catch (cause) {
        const presented = presentCauseError(
            runtimeT,
            cause,
            t("settings.instanceResources.mcpBudget.saveFailed"),
        );
        inputCause.value = presented.copy;
        logger.warn("Failed to save MCP budget cap", cause);
    } finally {
        saving.value = false;
    }
}

function upsertCap(saved: McpBudgetCap): void {
    const index = caps.value.findIndex(
        (cap) =>
            cap.scopeKind === saved.scopeKind &&
            cap.scopeId === saved.scopeId &&
            cap.serverName === saved.serverName,
    );
    if (index >= 0) caps.value.splice(index, 1, saved);
    else caps.value.push(saved);
    caps.value.sort((a, b) => a.serverName.localeCompare(b.serverName));
}

function edit(cap: McpBudgetCap): void {
    if (!loadEnabled.value) return;
    draft.serverName = cap.serverName;
    draft.maxCalls = cap.maxCalls === null ? "" : String(cap.maxCalls);
    draft.maxBytes = cap.maxBytes === null ? "" : String(cap.maxBytes);
    draft.softPct = String(cap.softPct);
    draft.period = cap.period ?? "month";
    draft.depthLimit = String(cap.depthLimit ?? 8);
    draft.runFanoutLimit = String(cap.runFanoutLimit ?? 8);
}

function capSummary(cap: McpBudgetCap): string {
    const unlimited = t("settings.instanceResources.mcpBudget.unlimited");
    return [
        `${t("settings.instanceResources.mcpBudget.calls")}: ${
            cap.maxCalls === null ? unlimited : String(cap.maxCalls)
        }`,
        `${t("settings.instanceResources.mcpBudget.bytes")}: ${
            cap.maxBytes === null ? unlimited : String(cap.maxBytes)
        }`,
        `${t("settings.instanceResources.mcpBudget.softPct")}: ${cap.softPct}%`,
        ...(props.layer === "instance"
            ? [
                  `${t("settings.instanceResources.mcpBudget.period")}: ${cap.period ?? "month"}`,
                  `${t("settings.instanceResources.mcpBudget.depthLimit")}: ${cap.depthLimit ?? 8}`,
                  `${t("settings.instanceResources.mcpBudget.runFanoutLimit")}: ${cap.runFanoutLimit ?? 8}`,
              ]
            : []),
    ].join(" · ");
}

function metricSummary(
    value: McpBudgetSnapshotLayer | undefined,
    metric: "calls" | "bytes",
): string {
    if (!value) return t("settings.instanceResources.mcpBudget.usageUnavailable");
    const reading = value[metric];
    const unlimited = t("settings.instanceResources.mcpBudget.unlimited");
    return t("settings.instanceResources.mcpBudget.metricSummary", {
        effective: reading.effective ?? unlimited,
        used: reading.used,
        remaining: reading.remaining ?? unlimited,
    });
}

function sourceLabel(value: McpBudgetSnapshotLayer | undefined): string {
    if (!value) return t("settings.instanceResources.mcpBudget.usageUnavailable");
    return t("settings.instanceResources.mcpBudget.source", {
        calls: value.calls.sourceLayer,
        bytes: value.bytes.sourceLayer,
    });
}

function goToInstanceBudget(): void {
    void router.push({
        path: "/resources/mcp",
        query: {
            layer: "INSTANCE",
            tab: "budget",
            ...(props.workspaceId ? { workspaceId: props.workspaceId } : {}),
        },
    });
}

const serverNamesKey = computed(() => props.serverNames.join("\u0000"));

watch(() => [scopeKind.value, scopeId.value, canWrite.value, serverNamesKey.value], load);
onMounted(load);
</script>

<template>
    <section
        class="rounded-lg border overflow-hidden"
        data-testid="mcp-budget-panel"
        :data-layer="layer"
    >
        <header class="bg-muted/30 px-4 py-3">
            <div class="flex flex-wrap items-start justify-between gap-2">
                <div class="min-w-0">
                    <p class="text-sm font-medium">
                        {{ t("settings.instanceResources.mcpBudget.title") }}
                    </p>
                    <p class="mt-0.5 text-xs text-muted-foreground">
                        {{ t("settings.instanceResources.mcpBudget.subtitle") }}
                    </p>
                </div>
                <Badge variant="outline" class="shrink-0 font-mono text-xs">
                    {{ scopeLabel }}
                </Badge>
            </div>
            <p class="mt-2 text-xs text-muted-foreground" data-testid="mcp-budget-run-readonly">
                {{ t("settings.instanceResources.mcpBudget.runDerived") }}
            </p>
        </header>

        <div class="border-t px-4 py-3">
            <div class="flex flex-wrap items-start gap-2 rounded-md bg-muted/40 px-3 py-2 text-xs">
                <Info class="mt-0.5 size-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
                <div class="min-w-0 flex-1 space-y-1 text-muted-foreground">
                    <p>{{ t("settings.instanceResources.mcpBudget.tokensUnsupported") }}</p>
                    <p v-if="layer !== 'instance'">
                        {{ t("settings.instanceResources.mcpBudget.childNarrowOnly") }}
                    </p>
                    <p>{{ t("settings.instanceResources.mcpBudget.usageExplanation") }}</p>
                </div>
            </div>

            <p
                v-if="layer !== 'instance' && !canWrite"
                role="status"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="mcp-budget-readonly"
            >
                {{ t("settings.instanceResources.mcpBudget.adminOnly") }}
            </p>
            <p
                v-if="layer !== 'instance' && !canWrite"
                class="mt-1 text-xs"
                data-testid="mcp-budget-instance-entry"
            >
                <Button
                    size="sm"
                    variant="outline"
                    :aria-label="t('settings.instanceResources.mcpBudget.openInstance')"
                    @click="goToInstanceBudget"
                >
                    {{ t("settings.instanceResources.mcpBudget.openInstance") }}
                </Button>
            </p>

            <template v-if="showCapList">
                <p v-if="loading" class="mt-3 text-xs text-muted-foreground">
                    {{ t("settings.instanceResources.mcpBudget.loading") }}
                </p>
                <p
                    v-else-if="loadCause"
                    role="alert"
                    class="mt-3 text-xs text-destructive"
                    data-testid="mcp-budget-load-failed"
                >
                    {{
                        presentCauseError(
                            runtimeT,
                            loadCause,
                            t("settings.instanceResources.mcpBudget.loadFailed"),
                        ).copy
                    }}
                </p>
                <div
                    v-else-if="visibleCaps.length === 0"
                    class="mt-3 text-xs text-muted-foreground"
                    data-testid="mcp-budget-empty"
                >
                    {{ t("settings.instanceResources.mcpBudget.empty") }}
                </div>
                <div v-else class="mt-3 space-y-1.5">
                    <div
                        v-for="cap in visibleCaps"
                        :key="`${cap.scopeKind}-${cap.scopeId}-${cap.serverName}`"
                        class="flex flex-wrap items-center justify-between gap-2 rounded border px-3 py-2"
                        data-testid="mcp-budget-cap-row"
                    >
                        <div class="min-w-0">
                            <div class="flex flex-wrap items-center gap-1.5">
                                <span class="text-sm font-medium">{{ cap.serverName }}</span>
                                <Badge
                                    :variant="cap.matchedLiveServer ? 'outline' : 'destructive'"
                                    class="text-xs"
                                >
                                    {{
                                        cap.matchedLiveServer
                                            ? t("settings.instanceResources.mcpBudget.matched")
                                            : t("settings.instanceResources.mcpBudget.unmatched")
                                    }}
                                </Badge>
                            </div>
                            <p class="mt-0.5 text-xs text-muted-foreground">
                                {{ capSummary(cap) }}
                            </p>
                            <p
                                class="mt-0.5 text-xs text-muted-foreground"
                                data-testid="mcp-budget-usage-calls"
                            >
                                {{ t("settings.instanceResources.mcpBudget.calls") }} ·
                                {{ metricSummary(snapshots[cap.serverName], "calls") }}
                            </p>
                            <p
                                class="text-xs text-muted-foreground"
                                data-testid="mcp-budget-usage-bytes"
                            >
                                {{ t("settings.instanceResources.mcpBudget.bytes") }} ·
                                {{ metricSummary(snapshots[cap.serverName], "bytes") }}
                            </p>
                            <p
                                class="mt-0.5 text-xs text-muted-foreground"
                                data-testid="mcp-budget-cap-source"
                            >
                                {{ sourceLabel(snapshots[cap.serverName]) }}
                            </p>
                            <p
                                v-if="snapshots[cap.serverName]?.softThresholdTriggered"
                                class="mt-1 text-xs text-amber-700"
                                data-testid="mcp-budget-soft-triggered"
                            >
                                {{
                                    t("settings.instanceResources.mcpBudget.softTriggered", {
                                        pct: snapshots[cap.serverName]?.softPct ?? cap.softPct,
                                    })
                                }}
                            </p>
                        </div>
                        <Button
                            v-if="canWrite"
                            size="sm"
                            variant="outline"
                            data-testid="mcp-budget-edit"
                            @click="edit(cap)"
                            >{{ t("settings.instanceResources.mcpBudget.edit") }}</Button
                        >
                    </div>
                </div>

                <div v-if="canWrite" class="mt-3 rounded-md border" data-testid="mcp-budget-editor">
                    <div class="border-b px-3 py-2 text-sm">
                        <span class="inline-flex items-center gap-1.5">
                            <Plus class="size-3.5" aria-hidden="true" />
                            {{ t("settings.instanceResources.mcpBudget.formTitle") }}
                        </span>
                    </div>
                    <div class="px-3 py-3">
                        <div class="grid gap-2 sm:grid-cols-2">
                            <label class="grid gap-1 text-xs">
                                <span>{{ t("settings.instanceResources.mcpBudget.server") }}</span>
                                <Input
                                    v-model="draft.serverName"
                                    :disabled="Boolean(serverName)"
                                    :list="serverNamesListId"
                                    data-form-field="text.required.short"
                                    data-testid="mcp-budget-server"
                                />
                                <datalist :id="serverNamesListId">
                                    <option
                                        v-for="name in candidateServers"
                                        :key="name"
                                        :value="name"
                                    />
                                </datalist>
                                <p
                                    v-if="serverNameValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(serverNameValidation.primaryIssue!.messageKey) }}
                                </p>
                            </label>
                            <label class="grid gap-1 text-xs">
                                <span>{{ t("settings.instanceResources.mcpBudget.softPct") }}</span>
                                <Input
                                    v-model="draft.softPct"
                                    type="number"
                                    min="0"
                                    max="100"
                                    data-form-field="number.integer.optional"
                                    data-testid="mcp-budget-soft-pct"
                                />
                                <p
                                    v-if="softPctValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(softPctValidation.primaryIssue!.messageKey) }}
                                </p>
                            </label>
                            <label class="grid gap-1 text-xs">
                                <span>{{
                                    t("settings.instanceResources.mcpBudget.maxCalls")
                                }}</span>
                                <Input
                                    v-model="draft.maxCalls"
                                    type="number"
                                    min="0"
                                    data-form-field="number.integer.optional"
                                    data-testid="mcp-budget-max-calls"
                                />
                                <p
                                    v-if="maxCallsValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(maxCallsValidation.primaryIssue!.messageKey) }}
                                </p>
                            </label>
                            <label class="grid gap-1 text-xs">
                                <span>{{
                                    t("settings.instanceResources.mcpBudget.maxBytes")
                                }}</span>
                                <Input
                                    v-model="draft.maxBytes"
                                    type="number"
                                    min="0"
                                    data-form-field="number.integer.optional"
                                    data-testid="mcp-budget-max-bytes"
                                />
                                <p
                                    v-if="maxBytesValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(maxBytesValidation.primaryIssue!.messageKey) }}
                                </p>
                            </label>
                        </div>
                        <div v-if="layer === 'instance'" class="mt-2 grid gap-2 sm:grid-cols-3">
                            <label class="grid gap-1 text-xs"
                                ><span>{{ t("settings.instanceResources.mcpBudget.period") }}</span
                                ><select
                                    v-model="draft.period"
                                    class="h-9 rounded-md border bg-background px-2"
                                    data-form-field="select.required"
                                >
                                    <option value="day">day</option>
                                    <option value="month">month</option>
                                </select>
                                <p
                                    v-if="periodValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(periodValidation.primaryIssue!.messageKey) }}
                                </p></label
                            >
                            <label class="grid gap-1 text-xs"
                                ><span>{{
                                    t("settings.instanceResources.mcpBudget.depthLimit")
                                }}</span
                                ><Input
                                    v-model="draft.depthLimit"
                                    type="number"
                                    min="1"
                                    data-form-field="number.integer.optional"
                                    data-testid="mcp-budget-depth"
                                />
                                <p
                                    v-if="depthLimitValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(depthLimitValidation.primaryIssue!.messageKey) }}
                                </p></label
                            >
                            <label class="grid gap-1 text-xs"
                                ><span>{{
                                    t("settings.instanceResources.mcpBudget.runFanoutLimit")
                                }}</span
                                ><Input
                                    v-model="draft.runFanoutLimit"
                                    type="number"
                                    min="1"
                                    data-form-field="number.integer.optional"
                                    data-testid="mcp-budget-fanout"
                                />
                                <p
                                    v-if="runFanoutLimitValidation.showError"
                                    class="text-xs text-destructive"
                                >
                                    {{ t(runFanoutLimitValidation.primaryIssue!.messageKey) }}
                                </p></label
                            >
                        </div>
                        <p
                            v-if="inputCause"
                            role="alert"
                            class="mt-2 text-xs text-destructive"
                            data-testid="mcp-budget-input-error"
                        >
                            {{ inputCause }}
                        </p>
                        <div class="mt-2 flex flex-wrap items-center gap-2">
                            <Button
                                size="sm"
                                :disabled="saving || submitDisabled"
                                data-testid="mcp-budget-save"
                                @click="save"
                            >
                                {{
                                    saving
                                        ? t("settings.instanceResources.mcpBudget.saving")
                                        : t("settings.instanceResources.mcpBudget.save")
                                }}
                            </Button>
                            <span class="text-xs text-muted-foreground">
                                {{ t("settings.instanceResources.mcpBudget.blankMeansUnlimited") }}
                            </span>
                        </div>
                    </div>
                </div>
            </template>
            <p class="mt-3 text-xs text-muted-foreground" data-testid="mcp-budget-run-readonly">
                {{ t("settings.instanceResources.mcpBudget.runLayerReadOnly") }}
            </p>
        </div>
    </section>
</template>
