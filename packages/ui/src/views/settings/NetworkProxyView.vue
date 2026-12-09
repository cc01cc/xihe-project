<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { RefreshCw } from "@lucide/vue";
import MotionStateIcon from "../../components/MotionStateIcon.vue";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import { Button } from "../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../components/ui/empty";
import { request } from "../../composables/api";
import { useConfigStore } from "../../stores/config";
import { useAuthStore } from "../../stores/auth";
import type { ProviderProxySelection } from "../../types/providerConnection";
import type { NodeDownloadProxyView } from "../../components/settings/useInstanceMcpRuntime";

/**
 * WUI-006（方案 A）：网络代理的只读入口。
 *
 * <p>这一页只回答「代理配置在哪里、现在生效什么」，不提供实例级写面。
 * 写面仍只在两个既有位置：
 * ① Provider 连接编辑页的「网络代理」（每连接 `system` / `direct`）；
 * ② MCP 实例页的「运行时下载代理」（只影响 Node/MCP 下载，不是全局出口）。</p>
 *
 * <p>数据面只复用已有端点：`GET /instance/mcp/runtimes/node/proxy`（需要
 * `cap:instance:admin`）与 `GET /provider-connections`（连接列表已带 `proxySelection`）。
 * 没有新增实例级读/写 API；「实例 Provider 默认与批准边界」在当前 CP 没有聚合读面，
 * 因此页面**不渲染**这一节，也不拿缺省值冒充边界。</p>
 */
const { t } = useI18n();
const auth = useAuthStore();
const configStore = useConfigStore();

const NODE_PROXY_PATH = "/instance/mcp/runtimes/node/proxy";

const nodeProxy = ref<NodeDownloadProxyView | null>(null);
const nodeProxyCause = ref<unknown>(null);
const nodeProxyLoading = ref(false);

const canReadNodeProxy = computed(() => auth.hasInstanceAdminCapability);
const connections = computed(() => configStore.providerConnections);
const connectionsLoaded = computed(() => configStore.providerConnectionsLoaded);
const connectionsError = computed(() => configStore.providerConnectionsError);

const providerRows = computed(() =>
    connections.value.map((connection) => ({
        id: connection.id,
        label: connection.label || connection.connectionKey,
        scope: connection.scope,
        selection: normalizeSelection(connection.proxySelection),
    })),
);

const configuredProviders = computed(
    () => providerRows.value.filter((row) => row.selection !== "system").length,
);

/** 连接代理的三种持久化拼法：`system`、`direct`、`proxy:<key>`（后者当前 UI 不提供入口）。 */
function normalizeSelection(raw: string | null | undefined): ProviderProxySelection | "proxy" {
    if (raw === "direct") return "direct";
    if (typeof raw === "string" && raw.startsWith("proxy:")) return "proxy";
    return "system";
}

function selectionLabel(selection: ProviderProxySelection | "proxy"): string {
    if (selection === "direct") return t("settings.proxy.selectionDirect");
    if (selection === "proxy") return t("settings.proxy.selectionRegistry");
    return t("settings.proxy.selectionSystem");
}

function selectionLabelFromWire(raw: string | null | undefined): string {
    return selectionLabel(normalizeSelection(raw));
}

function scopeLabel(scope: string): string {
    if (scope === "INSTANCE") return t("settings.providerHub.scopeInstance");
    if (scope === "WORKSPACE") return t("settings.providerHub.scopeWorkspace");
    return t("settings.providerHub.scopeUser");
}

function nodeProxySourceLabel(source: string | null | undefined): string {
    if (source === "instance") return t("settings.downloadProxy.sourceInstance");
    if (source === "legacy_config") return t("settings.downloadProxy.sourceLegacyConfig");
    if (source === "environment") return t("settings.downloadProxy.sourceEnvironment");
    if (source === "direct") return t("settings.downloadProxy.sourceDirect");
    return t("settings.proxy.sourceUnknown", { source: source ?? "—" });
}

const nodeProxySelection = computed(() => normalizeSelection(nodeProxy.value?.selection));

const environmentConfigured = computed(() => {
    const value = nodeProxy.value?.environment;
    return Boolean(value && value !== "none");
});

const systemProxyState = computed<"bypassed" | "registry" | "configured" | "missing" | "unknown">(
    () => {
        if (!nodeProxy.value) return "unknown";
        if (nodeProxy.value.configError) return "unknown";
        if (nodeProxySelection.value === "direct") return "bypassed";
        if (nodeProxySelection.value === "proxy") return "registry";
        return environmentConfigured.value ? "configured" : "missing";
    },
);

const systemProxyStateLabel = computed(() => {
    switch (systemProxyState.value) {
        case "bypassed":
            return t("settings.proxy.systemBypassed");
        case "registry":
            return t("settings.proxy.systemRegistry");
        case "configured":
            return t("settings.proxy.systemConfigured", {
                environment: nodeProxy.value?.environment,
            });
        case "missing":
            return t("settings.proxy.systemMissing");
        default:
            return t("settings.proxy.sourceUnknown", { source: nodeProxy.value?.source ?? "—" });
    }
});

const instanceDefaultLabel = computed(() => {
    if (!nodeProxy.value) return "";
    if (!nodeProxy.value.instanceDefaultSelection) {
        return t("settings.proxy.instanceDefaultUnset");
    }
    return selectionLabelFromWire(nodeProxy.value.instanceDefaultSelection);
});

const nodeProxyEndpoint = computed(() => {
    const view = nodeProxy.value;
    if (!view?.host) {
        if (!view) return t("settings.downloadProxy.noProxyNone");
        if (normalizeSelection(view.selection) === "direct")
            return t("settings.proxy.endpointDirect");
        if (normalizeSelection(view.selection) === "system") {
            return environmentConfigured.value
                ? t("settings.proxy.endpointSystem")
                : t("settings.proxy.endpointSystemMissing");
        }
        return t("settings.downloadProxy.noProxyNone");
    }
    return view.port ? `${view.host}:${view.port}` : view.host;
});

async function loadNodeProxy(): Promise<void> {
    if (!canReadNodeProxy.value) return;
    nodeProxyLoading.value = true;
    nodeProxyCause.value = null;
    try {
        nodeProxy.value = await request<NodeDownloadProxyView>(NODE_PROXY_PATH);
    } catch (cause) {
        nodeProxyCause.value = cause;
    } finally {
        nodeProxyLoading.value = false;
    }
}

async function refresh(): Promise<void> {
    await Promise.all([
        loadNodeProxy(),
        configStore.loadProviderConnections({ force: true }).catch(() => undefined),
    ]);
}

onMounted(async () => {
    await auth.ensureSelfPermissions();
    await refresh();
});
</script>

<template>
    <div data-testid="settings-network-proxy" class="mx-auto w-full max-w-6xl space-y-4 px-6">
        <SettingsSectionCard
            data-testid="settings-network-proxy-scope"
            :title="t('settings.proxy.scopeTitle')"
            :description="t('settings.proxy.scopeDescription')"
            :heading-level="2"
        >
            <template #actions>
                <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    :disabled="nodeProxyLoading"
                    :aria-label="t('settings.refresh')"
                    data-testid="settings-network-proxy-refresh"
                    @click="refresh"
                >
                    <MotionStateIcon v-if="nodeProxyLoading" :icon="RefreshCw" size="size-4" />
                    <RefreshCw v-else class="size-4" />
                    {{ t("settings.refresh") }}
                </Button>
            </template>

            <ul class="space-y-2 text-sm">
                <li class="flex items-baseline gap-2">
                    <span class="w-3 shrink-0 text-muted-foreground">·</span>
                    <span>{{ t("settings.proxy.scopeProvider") }}</span>
                </li>
                <li class="flex items-baseline gap-2">
                    <span class="w-3 shrink-0 text-muted-foreground">·</span>
                    <span>{{ t("settings.proxy.scopeDownload") }}</span>
                </li>
                <li class="flex items-baseline gap-2">
                    <span class="w-3 shrink-0 text-muted-foreground">·</span>
                    <span>{{ t("settings.proxy.scopeGlobalGap") }}</span>
                </li>
            </ul>
        </SettingsSectionCard>

        <SettingsSectionCard
            data-testid="settings-network-proxy-system"
            :title="t('settings.proxy.systemTitle')"
            :description="t('settings.proxy.systemDescription')"
            :heading-level="2"
        >
            <div
                v-if="!canReadNodeProxy"
                data-testid="settings-network-proxy-system-restricted"
                class="text-sm text-muted-foreground"
            >
                {{ t("settings.proxy.systemRestricted") }}
            </div>
            <div
                v-else-if="nodeProxyLoading"
                class="text-sm text-muted-foreground"
                data-testid="settings-network-proxy-system-loading"
            >
                {{ t("common.loading") }}
            </div>
            <div
                v-else-if="nodeProxyCause"
                class="text-sm text-destructive"
                data-testid="settings-network-proxy-system-error"
            >
                {{ t("settings.proxy.loadFailed") }}
            </div>
            <div
                v-else-if="nodeProxy"
                data-testid="settings-network-proxy-system-view"
                class="grid gap-x-6 gap-y-2 text-sm lg:grid-cols-2"
            >
                <div class="flex items-baseline gap-2">
                    <span class="shrink-0 text-muted-foreground whitespace-nowrap">{{
                        t("settings.downloadProxy.source")
                    }}</span>
                    <code
                        data-testid="settings-network-proxy-system-source"
                        class="min-w-0 break-all"
                    >
                        {{ nodeProxySourceLabel(nodeProxy.source) }}
                    </code>
                </div>
                <div class="flex items-baseline gap-2">
                    <span class="shrink-0 text-muted-foreground whitespace-nowrap">{{
                        t("settings.proxy.systemMode")
                    }}</span>
                    <span
                        data-testid="settings-network-proxy-system-mode"
                        class="min-w-0 break-words"
                    >
                        {{ systemProxyStateLabel }}
                    </span>
                </div>
                <div class="flex items-baseline gap-2">
                    <span class="shrink-0 text-muted-foreground whitespace-nowrap">{{
                        t("settings.proxy.instanceDefault")
                    }}</span>
                    <span
                        data-testid="settings-network-proxy-instance-default"
                        class="min-w-0 break-words"
                    >
                        {{ instanceDefaultLabel }}
                    </span>
                </div>
                <div class="flex items-baseline gap-2 lg:col-span-2">
                    <span class="shrink-0 text-muted-foreground whitespace-nowrap">{{
                        t("settings.proxy.systemEnvironment")
                    }}</span>
                    <code
                        data-testid="settings-network-proxy-system-environment"
                        class="min-w-0 break-all"
                    >
                        {{ nodeProxy.environment ?? t("settings.downloadProxy.noProxyNone") }}
                    </code>
                </div>
                <div class="flex items-baseline gap-2 lg:col-span-2">
                    <span class="shrink-0 text-muted-foreground whitespace-nowrap">{{
                        t("settings.downloadProxy.endpoint")
                    }}</span>
                    <code
                        data-testid="settings-network-proxy-system-endpoint"
                        class="min-w-0 break-all"
                    >
                        {{ nodeProxyEndpoint }}
                    </code>
                </div>
                <div
                    v-if="nodeProxy.configError"
                    data-testid="settings-network-proxy-system-config-error"
                    class="rounded-md border border-destructive/30 bg-destructive/5 px-3 py-2 text-xs text-destructive lg:col-span-2"
                >
                    {{ t("settings.downloadProxy.configError", { detail: nodeProxy.configError }) }}
                </div>
            </div>
        </SettingsSectionCard>

        <SettingsSectionCard
            data-testid="settings-network-proxy-providers"
            :title="t('settings.proxy.providerTitle')"
            :description="t('settings.proxy.providerDescription')"
            :heading-level="2"
        >
            <template #title-extra>
                <span
                    v-if="connectionsLoaded"
                    class="text-xs font-normal text-muted-foreground"
                    data-testid="settings-network-proxy-provider-summary"
                >
                    {{
                        t("settings.proxy.providerSummary", {
                            overrides: configuredProviders,
                            total: providerRows.length,
                        })
                    }}
                </span>
            </template>

            <div
                v-if="!connectionsLoaded && !connectionsError"
                class="text-sm text-muted-foreground"
                data-testid="settings-network-proxy-provider-loading"
            >
                {{ t("common.loading") }}
            </div>
            <div
                v-else-if="connectionsError"
                class="text-sm text-destructive"
                data-testid="settings-network-proxy-provider-error"
            >
                {{ t("settings.proxy.providerLoadFailed") }}
            </div>
            <Empty
                v-else-if="providerRows.length === 0"
                data-testid="settings-network-proxy-provider-empty"
                class="border-border"
            >
                <EmptyHeader>
                    <EmptyTitle>{{ t("settings.proxy.providerEmptyTitle") }}</EmptyTitle>
                    <EmptyDescription>
                        {{ t("settings.proxy.providerEmptyDescription") }}
                    </EmptyDescription>
                </EmptyHeader>
            </Empty>
            <div v-else class="overflow-x-auto">
                <table
                    data-testid="settings-network-proxy-provider-table"
                    class="w-full min-w-[36rem] border-collapse text-sm"
                >
                    <thead class="border-b text-left text-xs text-muted-foreground">
                        <tr>
                            <th scope="col" class="py-2 pr-4 font-medium">
                                {{ t("settings.proxy.columnConnection") }}
                            </th>
                            <th scope="col" class="py-2 pr-4 font-medium">
                                {{ t("settings.proxy.columnScope") }}
                            </th>
                            <th scope="col" class="py-2 pr-4 font-medium">
                                {{ t("settings.proxy.columnSelection") }}
                            </th>
                        </tr>
                    </thead>
                    <tbody class="divide-y">
                        <tr
                            v-for="row in providerRows"
                            :key="row.id"
                            :data-testid="`settings-network-proxy-provider-${row.id}`"
                        >
                            <td class="max-w-[20rem] truncate py-2 pr-4" :title="row.label">
                                {{ row.label }}
                            </td>
                            <td class="py-2 pr-4">{{ scopeLabel(row.scope) }}</td>
                            <td class="py-2 pr-4">
                                <span
                                    :data-selection="row.selection"
                                    class="rounded px-1.5 py-0.5 text-xs ring-1 ring-border ring-inset"
                                >
                                    {{ selectionLabel(row.selection) }}
                                </span>
                            </td>
                        </tr>
                    </tbody>
                </table>
            </div>
            <p class="mt-3 text-xs text-muted-foreground">
                {{ t("settings.proxy.providerEditHint") }}
            </p>
        </SettingsSectionCard>
    </div>
</template>
