<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, ChevronRight } from "@lucide/vue";
import { useAuditStore } from "../../stores/audit";
import { formatDateTime } from "../../lib/dateFormat";
import type { AuditEntry } from "@/types";
import AuditTracePanel from "./AuditTracePanel.vue";
import ToolChainPanel from "./ToolChainPanel.vue";
import { auditEntryTitle, auditLoadState, type AuditLoadState } from "./auditPresentation";

/**
 * task-2183 · MCP 资源详情内嵌的只读审计区块。
 *
 * <p><b>后端缺口</b>（已核 CP `AuditController.list` 与 `AuditReadService.listWhere`）：
 * `GET /api/v1/audit/entries` 有 `type/sessionId/workspaceId/principalId/status`，
 * **没有** tool / server 级过滤参数，`v_audit_entries` 也没有 server/tool 列。
 * 因此本区块按用户批准的口径只组合现役参数：`type=mcp_invocation` +
 * `workspaceId`（必须）/ `principalId`（可选），**不扩 API**。</p>
 *
 * <p>资源名过滤只能在返回结果上做展示层收窄：若 `summary` 与资源名不匹配，则不作为
 * 「该资源相关」记录列出；匹配不到时如实显示「该资源暂无 MCP 调用记录」，不伪造关联。</p>
 */
const props = withDefaults(
    defineProps<{
        workspaceId: string;
        /** 资源名（如 MCP server / tool 名）；用于展示层收窄并写入 scope 说明。 */
        resourceName?: string | null;
        /** 可选 principal；后端存在 `principalId` 过滤参数但现役 API client 未透传。 */
        principalId?: string | null;
        /** 内嵌在详情页，标题层级让给宿主时传 false。 */
        showHeading?: boolean;
    }>(),
    { resourceName: null, principalId: null, showHeading: true },
);

const { t } = useI18n();
const auditStore = useAuditStore();

const selectedEntryId = ref<string | null>(null);
const traceOpen = ref(false);
const rows = ref<AuditEntry[]>([]);
const failure = ref<unknown>(null);
const loading = ref(false);

const state = computed<AuditLoadState>(() =>
    auditLoadState({
        loading: loading.value,
        error: failure.value,
        entryCount: rows.value.length,
    }),
);

function matchesResource(entry: AuditEntry): boolean {
    const wanted = props.resourceName?.trim();
    if (!wanted) return true;
    // 展示层收窄：`summary` 是 CP 已白名单的 tool/server 名；匹配不到就不声称相关。
    return (entry.summary ?? "").toLowerCase().includes(wanted.toLowerCase());
}

async function load(): Promise<void> {
    selectedEntryId.value = null;
    traceOpen.value = false;
    auditStore.clearDetail();
    failure.value = null;
    if (!props.workspaceId) {
        rows.value = [];
        return;
    }
    loading.value = true;
    try {
        await auditStore.load({
            type: "mcp_invocation",
            workspaceId: props.workspaceId,
            page: 0,
            size: 20,
        });
        // `load` owns the request error and deliberately does not rethrow. Read the stored
        // cause here, otherwise a failed call would look like a successful empty result.
        failure.value = auditStore.error;
        rows.value = failure.value ? [] : auditStore.entries.filter(matchesResource);
    } catch (cause) {
        rows.value = [];
        failure.value = cause;
    } finally {
        loading.value = false;
    }
}

watch(
    () => [props.workspaceId, props.resourceName, props.principalId] as const,
    () => {
        void load();
    },
    { immediate: true },
);

async function toggleTrace(entry: AuditEntry): Promise<void> {
    if (traceOpen.value && selectedEntryId.value === entry.id) {
        traceOpen.value = false;
        selectedEntryId.value = null;
        auditStore.clearDetail();
        return;
    }
    selectedEntryId.value = entry.id;
    traceOpen.value = true;
    await auditStore.loadDetail(entry.type, entry.id);
}

function time(value?: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}
</script>

<template>
    <section data-testid="mcp-audit-panel" class="space-y-3" :data-audit-state="state">
        <header v-if="showHeading" class="space-y-1">
            <h2 class="text-base font-medium">{{ t("auditPanels.mcpTitle") }}</h2>
            <p class="text-xs leading-5 text-muted-foreground">
                {{ t("auditPanels.mcpSubtitle") }}
            </p>
        </header>
        <p data-testid="mcp-audit-scope" class="text-xs text-muted-foreground">
            {{ t("auditPanels.scopeMcp") }}
            <template v-if="resourceName"> · {{ resourceName }}</template>
        </p>
        <p
            v-if="principalId"
            data-testid="mcp-audit-principal-gap"
            class="text-xs text-muted-foreground"
        >
            {{ t("auditPanels.mcpPrincipalScope") }} · {{ t("auditPanels.mcpPrincipalMissing") }}
        </p>

        <p
            v-if="state === 'loading'"
            data-testid="mcp-audit-loading"
            class="text-sm text-muted-foreground"
        >
            {{ t("common.loading") }}
        </p>
        <div
            v-else-if="state === 'denied'"
            data-testid="mcp-audit-denied"
            role="alert"
            class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
        >
            <p class="font-medium">{{ t("auditPanels.deniedTitle") }}</p>
            <p class="mt-1 text-xs text-muted-foreground">{{ t("auditPanels.deniedBody") }}</p>
        </div>
        <div
            v-else-if="state === 'failed'"
            data-testid="mcp-audit-failed"
            role="alert"
            class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
        >
            <p class="font-medium">{{ t("auditPanels.failedTitle") }}</p>
            <p class="mt-1 text-xs text-muted-foreground">{{ t("auditPanels.failedBody") }}</p>
            <button
                type="button"
                data-testid="mcp-audit-retry"
                class="mt-2 rounded border px-2 py-1 text-xs hover:bg-accent"
                @click="load"
            >
                {{ t("auditPanels.retry") }}
            </button>
        </div>
        <p
            v-else-if="state === 'empty'"
            data-testid="mcp-audit-empty"
            class="rounded-md border border-dashed px-3 py-4 text-sm text-muted-foreground"
        >
            {{ t("auditPanels.emptyMcp") }}
        </p>
        <ul v-else class="divide-y divide-border rounded-md border">
            <li v-for="entry in rows" :key="entry.id">
                <button
                    type="button"
                    class="flex w-full items-start gap-3 px-3 py-2 text-left hover:bg-muted/50"
                    :aria-expanded="traceOpen && selectedEntryId === entry.id"
                    :data-testid="`mcp-audit-entry-${entry.id}`"
                    @click="toggleTrace(entry)"
                >
                    <ChevronDown
                        v-if="traceOpen && selectedEntryId === entry.id"
                        class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <ChevronRight
                        v-else
                        class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <span class="min-w-0 flex-1">
                        <span class="block truncate text-sm font-medium">
                            {{ auditEntryTitle(entry, t("auditPanels.toolFallback")) }}
                        </span>
                        <span
                            class="mt-0.5 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                        >
                            <span>{{ entry.status }}</span>
                            <span>{{ time(entry.createdAt) }}</span>
                        </span>
                    </span>
                </button>
                <AuditTracePanel
                    v-if="traceOpen && selectedEntryId === entry.id"
                    class="border-t px-3 py-3"
                    :detail="
                        auditStore.selectedDetail?.entry.id === entry.id
                            ? auditStore.selectedDetail
                            : null
                    "
                    :loading="auditStore.detailLoading"
                />
            </li>
        </ul>
        <div v-if="state === 'ready' || state === 'empty'" class="border-t pt-3">
            <ToolChainPanel :entries="rows" :loading="loading" />
        </div>
    </section>
</template>
