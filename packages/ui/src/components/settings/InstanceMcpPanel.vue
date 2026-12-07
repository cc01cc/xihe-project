<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import {
    Download,
    HardDrive,
    Info,
    Pencil,
    Plug,
    Plus,
    Radar,
    RefreshCw,
    Trash2,
} from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";

import { useAuthStore } from "../../stores/auth";
import { request } from "../../composables/api";
import { formatFileSize } from "../../lib/fileSize";
import { logger } from "../../lib/logger";
import {
    createInstanceMcpServer,
    deleteInstanceMcpServer,
    listInstanceCredentials,
    listInstanceMcpServers,
    probeInstanceMcpServer,
    updateInstanceMcpServer,
    type InstanceCredential,
    type InstanceMcpProbeResult,
    type InstanceMcpServer,
} from "../../services/instanceResources";
import InstanceMcpFormDialog from "./InstanceMcpFormDialog.vue";
import InstanceMcpCatalogSection from "./InstanceMcpCatalogSection.vue";
import type { InstanceMcpFormPayload } from "./instanceMcpForm";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import { Card, CardContent } from "../ui/card";
import { Skeleton } from "../ui/skeleton";
import { Empty, EmptyContent, EmptyHeader, EmptyMedia, EmptyTitle } from "../ui/empty";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";
import SettingsErrorSurface from "./SettingsErrorSurface.vue";
import { Alert, AlertDescription } from "../ui/alert";
import ResourceDetailLink from "../resources/ResourceDetailLink.vue";

const NODE_RUNTIME_PATH = "/instance/mcp/runtimes/node";

interface ManagedNodeRuntimeStatus {
    kind: string;
    version: string;
    platform: string;
    state: string;
    installDir: string;
    executablePath: string | null;
    sourceKind: string;
    source: string;
    downloadBytes: number;
    downloadedBytes: number;
    installedBytes: number;
    probedVersion: string | null;
    pathIsolated: boolean;
    errorCode: string | null;
    errorDetail: string | null;
    checkedAt: string;
}

interface NodeDownloadProxyView {
    source: "instance" | "legacy_config" | "environment" | "direct" | string;
    selection: string | null;
    proxyKey: string | null;
    protocol: string | null;
    host: string | null;
    port: number | null;
    credentialId: string | null;
    noProxy: string[];
    legacyConfig: string | null;
    environment: string | null;
    direct: boolean;
    instanceDefaultSelection: string | null;
    approvedProxyKeys: string[];
    allowDirect: boolean | null;
    revision: number;
    configError: string | null;
}

interface NodeDownloadProxyTestResult {
    source: string;
    proxyKey: string | null;
    endpoint: string | null;
    result: string;
    httpStatus: number | null;
    elapsedMs: number;
    errorCode: string | null;
}

/**
 * task-1494 · 实例「MCP」工具页（资源区 · 工具组）。
 *
 * <p>权限：五个端点都要求 `cap:instance:admin`，GET 也不例外；非管理员不取数、不渲染管理面。</p>
 * <p>动作：列表 / 注册 / 编辑 / 删除 / 探测；名称是资源身份，注册后不可改名。</p>
 */
const { t } = useI18n();
const auth = useAuthStore();

const canManage = computed(() => auth.hasInstanceAdminCapability);

const servers = ref<InstanceMcpServer[]>([]);
const credentialOptions = ref<InstanceCredential[]>([]);
const loading = ref(false);
const loadCause = ref<unknown>(null);
const submitting = ref(false);
const actionError = ref<string | null>(null);

const formOpen = ref(false);
const formMode = ref<"create" | "edit">("create");
const editing = ref<InstanceMcpServer | null>(null);

const deleteTarget = ref<InstanceMcpServer | null>(null);
const probingId = ref<string | null>(null);
const probeResults = ref<Record<string, InstanceMcpProbeResult>>({});

const nodeRuntime = ref<ManagedNodeRuntimeStatus | null>(null);
const nodeRuntimeCause = ref<unknown>(null);
const nodeRuntimeLoading = ref(false);
const nodeRuntimeSubmitting = ref(false);
const nodeRuntimeInstallConfirmOpen = ref(false);
const nodeRuntimeUninstallConfirmOpen = ref(false);
const nodeProxy = ref<NodeDownloadProxyView | null>(null);
const nodeProxyCause = ref<unknown>(null);
const nodeProxySubmitting = ref(false);
const nodeProxyTest = ref<NodeDownloadProxyTestResult | null>(null);
const nodeProxyTestCause = ref<unknown>(null);
const nodeProxyEntry = ref({
    proxyKey: "",
    url: "http://",
    credentialId: "",
    noProxy: "",
});
let nodeRuntimePollTimer: ReturnType<typeof setInterval> | null = null;

const countLabel = computed(() =>
    t("settings.instanceResources.mcp.count", { count: servers.value.length }),
);
const nodeRuntimeState = computed(() => nodeRuntime.value?.state ?? "not_installed");
const nodeRuntimeBusy = computed(() =>
    ["downloading", "verifying", "installing"].includes(nodeRuntimeState.value),
);
const nodeRuntimeInstalled = computed(() => nodeRuntimeState.value === "installed");
const nodeRuntimeCanInstall = computed(
    () =>
        nodeRuntime.value !== null &&
        !nodeRuntimeBusy.value &&
        !nodeRuntimeInstalled.value &&
        !nodeRuntimeSubmitting.value,
);
const nodeRuntimeProgress = computed(() => {
    const total = nodeRuntime.value?.downloadBytes ?? 0;
    const downloaded = nodeRuntime.value?.downloadedBytes ?? 0;
    if (total <= 0) return 0;
    return Math.max(0, Math.min(100, Math.round((downloaded / total) * 100)));
});
const nodeRuntimeVariant = computed<"default" | "outline" | "destructive">(() => {
    if (nodeRuntimeInstalled.value) return "default";
    if (nodeRuntimeState.value === "failed" || nodeRuntimeState.value === "invalid") {
        return "destructive";
    }
    return "outline";
});

function nodeProxySourceLabel(source: string): string {
    if (source === "instance") {
        return t("settings.downloadProxy.sourceInstance");
    }
    if (source === "legacy_config") {
        return t("settings.downloadProxy.sourceLegacyConfig");
    }
    if (source === "environment") {
        return t("settings.downloadProxy.sourceEnvironment");
    }
    return t("settings.downloadProxy.sourceDirect");
}

function nodeProxyEndpoint(view: NodeDownloadProxyView): string {
    return view.host ? `${view.host}${view.port ? `:${view.port}` : ""}` : "—";
}

function transportLabel(transport: string): string {
    if (transport === "sse") return t("settings.instanceResources.mcp.transportSse");
    if (transport === "stdio") return t("settings.instanceResources.mcp.transportStdio");
    return t("settings.instanceResources.mcp.transportHttp");
}

function credentialLabel(credentialId: string | null): string {
    if (!credentialId) return t("settings.instanceResources.mcp.credentialUnbound");
    const match = credentialOptions.value.find((option) => option.id === credentialId);
    return match ? match.label : t("settings.instanceResources.mcp.credentialBound");
}

function toolsLabel(server: InstanceMcpServer): string {
    if (!server.toolAllowlist || server.toolAllowlist.length === 0) {
        return t("settings.instanceResources.mcp.toolsAll");
    }
    return t("settings.instanceResources.mcp.toolsCount", {
        count: server.toolAllowlist.length,
    });
}

function probeState(server: InstanceMcpServer): InstanceMcpProbeResult["result"] | null {
    return probeResults.value[server.id]?.result ?? null;
}

function probeLabel(server: InstanceMcpServer): string {
    const state = probeState(server);
    if (state === "ready") return t("settings.instanceResources.mcp.probeReady");
    if (state === "credential_required") {
        return t("settings.instanceResources.mcp.probeCredentialRequired");
    }
    if (state === "unreachable") return t("settings.instanceResources.mcp.probeUnreachable");
    return t("settings.instanceResources.mcp.probe");
}

function probeVariant(server: InstanceMcpServer): "default" | "outline" | "destructive" {
    const state = probeState(server);
    if (state === "ready") return "default";
    if (state === "credential_required") return "outline";
    return "destructive";
}

function probeTitle(server: InstanceMcpServer): string {
    const result = probeResults.value[server.id];
    if (!result) return t("settings.instanceResources.mcp.probeHint");
    const parts = [probeLabel(server)];
    if (result.status !== null) parts.push(`HTTP ${result.status}`);
    if (result.detail) parts.push(result.detail);
    return parts.join(" · ");
}

async function load(): Promise<void> {
    if (!canManage.value) return;
    loading.value = true;
    loadCause.value = null;
    try {
        const payload = await listInstanceMcpServers();
        servers.value = payload.servers;
    } catch (cause) {
        loadCause.value = cause;
        logger.warn("Failed to load instance MCP servers", cause);
    } finally {
        loading.value = false;
    }
}

async function loadNodeRuntime(quiet = false): Promise<void> {
    if (!canManage.value) return;
    if (!quiet) nodeRuntimeLoading.value = true;
    nodeRuntimeCause.value = null;
    try {
        nodeRuntime.value = await request<ManagedNodeRuntimeStatus>(NODE_RUNTIME_PATH);
    } catch (cause) {
        nodeRuntimeCause.value = cause;
        logger.warn("Failed to load the managed Node runtime", cause);
    } finally {
        if (!quiet) nodeRuntimeLoading.value = false;
    }
}

function stopNodeRuntimePoll(): void {
    if (nodeRuntimePollTimer !== null) {
        clearInterval(nodeRuntimePollTimer);
        nodeRuntimePollTimer = null;
    }
}

function startNodeRuntimePoll(): void {
    stopNodeRuntimePoll();
    nodeRuntimePollTimer = setInterval(() => {
        void loadNodeRuntime(true);
    }, 1000);
}

async function installNodeRuntime(): Promise<void> {
    if (!nodeRuntimeCanInstall.value) return;
    nodeRuntimeInstallConfirmOpen.value = false;
    nodeRuntimeSubmitting.value = true;
    nodeRuntimeCause.value = null;
    startNodeRuntimePoll();
    try {
        nodeRuntime.value = await request<ManagedNodeRuntimeStatus>(
            `${NODE_RUNTIME_PATH}/install`,
            {
                method: "POST",
                body: JSON.stringify({ confirm: true }),
            },
        );
    } catch (cause) {
        nodeRuntimeCause.value = cause;
        logger.warn("Failed to install the managed Node runtime", cause);
    } finally {
        stopNodeRuntimePoll();
        nodeRuntimeSubmitting.value = false;
        await loadNodeRuntime(true);
    }
}

async function uninstallNodeRuntime(): Promise<void> {
    if (nodeRuntimeSubmitting.value) return;
    nodeRuntimeUninstallConfirmOpen.value = false;
    nodeRuntimeSubmitting.value = true;
    nodeRuntimeCause.value = null;
    try {
        nodeRuntime.value = await request<ManagedNodeRuntimeStatus>(NODE_RUNTIME_PATH, {
            method: "DELETE",
        });
    } catch (cause) {
        nodeRuntimeCause.value = cause;
        logger.warn("Failed to uninstall the managed Node runtime", cause);
    } finally {
        nodeRuntimeSubmitting.value = false;
    }
}

/** 凭据候选只服务管理表单；取不到就只剩「不引用凭据」，不拖垮整页。 */
async function loadCredentialOptions(): Promise<void> {
    try {
        const payload = await listInstanceCredentials();
        credentialOptions.value = payload.credentials;
    } catch (cause) {
        credentialOptions.value = [];
        logger.warn("Failed to load instance credentials for the MCP form", cause);
    }
}

async function loadNodeProxy(): Promise<void> {
    if (!canManage.value) return;
    nodeProxyCause.value = null;
    try {
        nodeProxy.value = await request<NodeDownloadProxyView>(`${NODE_RUNTIME_PATH}/proxy`);
        nodeProxyEntry.value = {
            proxyKey: nodeProxy.value.proxyKey ?? "",
            url: nodeProxy.value.host
                ? `http://${nodeProxy.value.host}:${nodeProxy.value.port ?? 80}`
                : "http://",
            credentialId: nodeProxy.value.credentialId ?? "",
            noProxy: nodeProxy.value.noProxy.join(", "),
        };
    } catch (cause) {
        nodeProxyCause.value = cause;
        logger.warn("Failed to load the Node download proxy", cause);
    }
}

async function testNodeProxy(): Promise<void> {
    if (nodeProxySubmitting.value) return;
    nodeProxySubmitting.value = true;
    nodeProxyTest.value = null;
    nodeProxyTestCause.value = null;
    try {
        const urlValue = nodeProxyEntry.value.url.trim();
        const body =
            urlValue && urlValue !== "http://"
                ? {
                      host: new URL(urlValue).hostname,
                      port: new URL(urlValue).port ? Number(new URL(urlValue).port) : 80,
                      protocol: "http",
                      credentialId: nodeProxyEntry.value.credentialId || null,
                      noProxy: nodeProxyEntry.value.noProxy
                          .split(/[,\s]+/)
                          .map((value) => value.trim())
                          .filter(Boolean),
                  }
                : {};
        nodeProxyTest.value = await request<NodeDownloadProxyTestResult>(
            `${NODE_RUNTIME_PATH}/proxy/test`,
            { method: "POST", body: JSON.stringify(body) },
        );
    } catch (cause) {
        nodeProxyTestCause.value = cause;
    } finally {
        nodeProxySubmitting.value = false;
    }
}

function parseProxyUrl(raw: string): { host: string; port: number } {
    const url = new URL(raw.trim());
    const port = url.port ? Number(url.port) : 80;
    return { host: url.hostname, port };
}

async function saveNodeProxyEntry(): Promise<void> {
    if (nodeProxySubmitting.value) return;
    nodeProxySubmitting.value = true;
    nodeProxyCause.value = null;
    try {
        const endpoint = parseProxyUrl(nodeProxyEntry.value.url);
        const noProxy = nodeProxyEntry.value.noProxy
            .split(/[,\s]+/)
            .map((value) => value.trim())
            .filter(Boolean);
        nodeProxy.value = await request<NodeDownloadProxyView>(`${NODE_RUNTIME_PATH}/proxy/entry`, {
            method: "PUT",
            body: JSON.stringify({
                proxyKey: nodeProxyEntry.value.proxyKey.trim(),
                label: nodeProxyEntry.value.proxyKey.trim(),
                protocol: "http",
                host: endpoint.host,
                port: endpoint.port,
                credentialId: nodeProxyEntry.value.credentialId || null,
                noProxy,
            }),
        });
        toast.success(t("settings.downloadProxy.saved"));
    } catch (cause) {
        nodeProxyCause.value = cause;
    } finally {
        nodeProxySubmitting.value = false;
    }
}

watch(
    [() => auth.isAuthenticated, canManage],
    ([authenticated, allowed]) => {
        if (!authenticated) return;
        if (!allowed) {
            servers.value = [];
            nodeRuntime.value = null;
            nodeRuntimeCause.value = null;
            loadCause.value = null;
            loading.value = false;
            nodeRuntimeLoading.value = false;
            nodeProxy.value = null;
            nodeProxyCause.value = null;
            return;
        }
        void load();
        void loadCredentialOptions();
        void loadNodeRuntime();
        void loadNodeProxy();
    },
    { immediate: true },
);

onBeforeUnmount(stopNodeRuntimePoll);

function openCreate(): void {
    formMode.value = "create";
    editing.value = null;
    actionError.value = null;
    formOpen.value = true;
}

function openEdit(server: InstanceMcpServer): void {
    formMode.value = "edit";
    editing.value = server;
    actionError.value = null;
    formOpen.value = true;
}

async function saveForm(payload: InstanceMcpFormPayload): Promise<void> {
    if (submitting.value) return;
    submitting.value = true;
    actionError.value = null;
    try {
        if (formMode.value === "create") {
            await createInstanceMcpServer({
                name: payload.name,
                transport: payload.transport,
                url: payload.url,
                ...(payload.command ? { command: payload.command } : {}),
                ...(payload.args ? { args: payload.args } : {}),
                enabled: payload.enabled,
                toolAllowlist: payload.toolAllowlist,
                ...(payload.credentialId ? { credentialId: payload.credentialId } : {}),
            });
            toast.success(t("settings.instanceResources.mcp.created"));
        } else if (editing.value) {
            await updateInstanceMcpServer(editing.value.name, {
                transport: payload.transport,
                url: payload.url,
                ...(payload.command ? { command: payload.command } : {}),
                ...(payload.args ? { args: payload.args } : {}),
                enabled: payload.enabled,
                toolAllowlist: payload.toolAllowlist,
                credentialId: payload.credentialId,
            });
            toast.success(t("settings.instanceResources.mcp.updated"));
        }
        formOpen.value = false;
        await load();
    } catch (cause) {
        actionError.value = t("settings.instanceResources.actionFailed");
        logger.warn("Failed to save instance MCP server", cause);
    } finally {
        submitting.value = false;
    }
}

async function runProbe(server: InstanceMcpServer): Promise<void> {
    if (probingId.value) return;
    probingId.value = server.id;
    try {
        const result = await probeInstanceMcpServer(server.name);
        probeResults.value = { ...probeResults.value, [server.id]: result };
    } catch (cause) {
        actionError.value = t("settings.instanceResources.actionFailed");
        logger.warn("Failed to probe instance MCP server", cause);
    } finally {
        probingId.value = null;
    }
}

async function confirmDelete(): Promise<void> {
    const target = deleteTarget.value;
    if (!target) return;
    submitting.value = true;
    try {
        await deleteInstanceMcpServer(target.name);
        deleteTarget.value = null;
        toast.success(t("settings.instanceResources.mcp.deleted"));
        await load();
    } catch (cause) {
        actionError.value = t("settings.instanceResources.actionFailed");
        logger.warn("Failed to delete instance MCP server", cause);
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <section data-testid="instance-mcp-panel" class="space-y-4">
        <template v-if="auth.isAuthenticated">
            <header class="flex flex-wrap items-center justify-between gap-2">
                <div class="min-w-0">
                    <h2 class="text-base font-medium" data-testid="instance-mcp-heading">
                        {{ t("settings.instanceResources.mcp.title") }}
                    </h2>
                    <p
                        class="mt-1 text-xs leading-5 text-muted-foreground"
                        :title="t('settings.instanceResources.mcp.subtitleHint')"
                    >
                        {{ t("settings.instanceResources.mcp.subtitle") }}
                    </p>
                </div>
                <div v-if="canManage" class="flex items-center gap-2">
                    <span class="text-xs text-muted-foreground">{{ countLabel }}</span>
                    <Button data-testid="instance-mcp-create" @click="openCreate">
                        <Plus class="size-4" aria-hidden="true" />
                        {{ t("settings.instanceResources.mcp.createCta") }}
                    </Button>
                </div>
            </header>

            <!-- 非管理员：不取数、不渲染列表/新建/编辑/删除；只说明原因，不显示 403 原文。 -->
            <Alert
                v-if="!canManage"
                data-testid="instance-mcp-admin-only"
                role="status"
                class="rounded-md border-border bg-muted/40 px-3 py-2 text-xs leading-5 text-muted-foreground"
            >
                <Info class="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
                <AlertDescription class="text-pretty text-xs leading-5 text-muted-foreground">
                    <span class="font-medium text-foreground">{{
                        t("settings.instanceResources.mcp.adminOnlyTitle")
                    }}</span>
                    {{ t("settings.instanceResources.mcp.adminOnlyBody") }}
                </AlertDescription>
            </Alert>

            <template v-if="canManage">
                <SettingsErrorSurface :cause="loadCause" :retry="load" />
                <p
                    v-if="nodeRuntimeCause"
                    data-testid="instance-node-runtime-load-error"
                    class="flex items-center justify-between gap-2 rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    <span>{{ t("settings.instanceResources.actionFailed") }}</span>
                    <Button variant="ghost" size="sm" @click="loadNodeRuntime()">
                        {{ t("settings.errorSurface.retry") }}
                    </Button>
                </p>
                <p
                    v-if="actionError && !formOpen"
                    data-testid="instance-mcp-action-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ actionError }}
                </p>

                <Card data-testid="instance-node-runtime">
                    <CardContent class="space-y-3 pt-4">
                        <div class="flex flex-wrap items-start justify-between gap-3">
                            <div class="min-w-0">
                                <div class="flex flex-wrap items-center gap-2">
                                    <HardDrive
                                        class="size-4 text-muted-foreground"
                                        aria-hidden="true"
                                    />
                                    <span class="text-sm font-medium">Node.js</span>
                                    <Badge
                                        :variant="nodeRuntimeVariant"
                                        class="font-mono font-normal"
                                        data-testid="instance-node-runtime-state"
                                    >
                                        {{ nodeRuntimeState }}
                                    </Badge>
                                    <Loader2
                                        v-if="nodeRuntimeBusy || nodeRuntimeSubmitting"
                                        class="size-3.5 text-muted-foreground"
                                        aria-hidden="true"
                                    />
                                </div>
                                <p class="mt-1 text-xs text-muted-foreground">
                                    <code>{{ nodeRuntime?.version ?? "—" }}</code>
                                    ·
                                    <code>{{ nodeRuntime?.platform ?? "—" }}</code>
                                </p>
                            </div>
                            <div class="flex items-center gap-2">
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    data-testid="instance-node-runtime-refresh"
                                    :disabled="nodeRuntimeLoading"
                                    :title="t('settings.mcpCatalog.refresh')"
                                    @click="loadNodeRuntime()"
                                >
                                    <Loader2
                                        v-if="nodeRuntimeLoading"
                                        class="size-3.5"
                                        aria-hidden="true"
                                    />
                                    <RefreshCw v-else class="size-3.5" aria-hidden="true" />
                                </Button>
                                <Button
                                    v-if="nodeRuntimeCanInstall"
                                    size="sm"
                                    data-testid="instance-node-runtime-install"
                                    @click="nodeRuntimeInstallConfirmOpen = true"
                                >
                                    <Download class="size-3.5" aria-hidden="true" />
                                    {{ t("settings.mcpCatalog.add") }} Node.js
                                </Button>
                                <Button
                                    v-else-if="nodeRuntimeInstalled"
                                    variant="destructive"
                                    size="sm"
                                    data-testid="instance-node-runtime-uninstall"
                                    :disabled="nodeRuntimeSubmitting"
                                    @click="nodeRuntimeUninstallConfirmOpen = true"
                                >
                                    <Trash2 class="size-3.5" aria-hidden="true" />
                                    {{ t("settings.instanceResources.delete") }} Node.js
                                </Button>
                            </div>
                        </div>

                        <div
                            v-if="nodeRuntimeState === 'downloading'"
                            class="space-y-1"
                            data-testid="instance-node-runtime-progress"
                        >
                            <div
                                class="flex items-center justify-between text-xs text-muted-foreground"
                            >
                                <span>{{ t("settings.importSize") }}</span>
                                <span>
                                    {{ formatFileSize(nodeRuntime?.downloadedBytes ?? 0) }} /
                                    {{ formatFileSize(nodeRuntime?.downloadBytes ?? 0) }}
                                </span>
                            </div>
                            <div class="h-1.5 overflow-hidden rounded-full bg-muted">
                                <div
                                    class="h-full bg-primary transition-[width]"
                                    :style="{ width: `${nodeRuntimeProgress}%` }"
                                />
                            </div>
                        </div>

                        <dl
                            class="grid grid-cols-[7rem_1fr] gap-x-3 gap-y-1 text-xs"
                            data-testid="instance-node-runtime-readings"
                        >
                            <dt class="text-muted-foreground">
                                {{ t("settings.importSize") }}
                            </dt>
                            <dd>{{ formatFileSize(nodeRuntime?.downloadBytes ?? 0) }}</dd>
                            <dt class="text-muted-foreground">
                                {{ t("settings.mcpCatalog.runtime") }}
                            </dt>
                            <dd class="break-all font-mono">
                                {{ nodeRuntime?.probedVersion ?? nodeRuntime?.version ?? "—" }}
                            </dd>
                            <dt class="text-muted-foreground">PATH</dt>
                            <dd>
                                <code>{{ nodeRuntime?.pathIsolated ?? "—" }}</code>
                            </dd>
                            <dt class="text-muted-foreground">installDir</dt>
                            <dd class="break-all font-mono">
                                {{ nodeRuntime?.installDir ?? "—" }}
                            </dd>
                            <dt class="text-muted-foreground">NODE_EXE</dt>
                            <dd class="break-all font-mono">
                                {{ nodeRuntime?.executablePath ?? "—" }}
                            </dd>
                            <dt class="text-muted-foreground">source</dt>
                            <dd class="break-all font-mono">
                                {{ nodeRuntime?.sourceKind ?? "—" }}
                                ·
                                {{ nodeRuntime?.source ?? "—" }}
                            </dd>
                            <dt class="text-muted-foreground">installedBytes</dt>
                            <dd>{{ formatFileSize(nodeRuntime?.installedBytes ?? 0) }}</dd>
                        </dl>

                        <p
                            v-if="nodeRuntime?.errorCode"
                            data-testid="instance-node-runtime-error"
                            class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                        >
                            <code>{{ nodeRuntime.errorCode }}</code>
                            <span v-if="nodeRuntime.errorDetail">
                                · {{ nodeRuntime.errorDetail }}
                            </span>
                        </p>

                        <section
                            data-testid="instance-node-download-proxy"
                            class="rounded-md border border-border p-3"
                        >
                            <div class="flex flex-wrap items-start justify-between gap-2">
                                <div class="min-w-0">
                                    <p class="text-xs font-medium">
                                        {{ t("settings.downloadProxy.title") }}
                                    </p>
                                    <p class="mt-0.5 text-xs text-muted-foreground">
                                        {{ t("settings.downloadProxy.scopeNote") }}
                                    </p>
                                </div>
                                <Button
                                    variant="ghost"
                                    size="sm"
                                    data-testid="instance-node-download-proxy-test"
                                    :disabled="nodeProxySubmitting || !nodeProxy"
                                    @click="testNodeProxy"
                                >
                                    <Loader2
                                        v-if="nodeProxySubmitting"
                                        class="size-3.5"
                                        aria-hidden="true"
                                    />
                                    {{ t("settings.downloadProxy.test") }}
                                </Button>
                            </div>

                            <p
                                v-if="nodeProxyCause"
                                data-testid="instance-node-download-proxy-error"
                                class="mt-2 rounded-md border border-destructive/30 px-2 py-1 text-xs text-destructive"
                            >
                                {{ t("settings.instanceResources.actionFailed") }}
                                <Button variant="ghost" size="sm" @click="loadNodeProxy">
                                    {{ t("settings.errorSurface.retry") }}
                                </Button>
                            </p>
                            <dl
                                v-else-if="nodeProxy"
                                class="mt-2 grid grid-cols-[7rem_1fr] gap-x-3 gap-y-1 text-xs"
                            >
                                <dt class="text-muted-foreground">
                                    {{ t("settings.downloadProxy.source") }}
                                </dt>
                                <dd data-testid="instance-node-download-proxy-source">
                                    {{ nodeProxySourceLabel(nodeProxy.source) }}
                                </dd>
                                <dt class="text-muted-foreground">
                                    {{ t("settings.downloadProxy.endpoint") }}
                                </dt>
                                <dd class="break-all font-mono">
                                    {{ nodeProxyEndpoint(nodeProxy) }}
                                </dd>
                                <dt class="text-muted-foreground">
                                    {{ t("settings.downloadProxy.credential") }}
                                </dt>
                                <dd class="break-all font-mono">
                                    {{
                                        nodeProxy.credentialId
                                            ? credentialLabel(nodeProxy.credentialId)
                                            : t("settings.downloadProxy.credentialNone")
                                    }}
                                </dd>
                                <dt class="text-muted-foreground">
                                    {{ t("settings.downloadProxy.noProxy") }}
                                </dt>
                                <dd class="break-all font-mono">
                                    {{
                                        nodeProxy.noProxy.length
                                            ? nodeProxy.noProxy.join(" · ")
                                            : t("settings.downloadProxy.noProxyNone")
                                    }}
                                </dd>
                            </dl>

                            <p
                                v-if="nodeProxy?.configError"
                                data-testid="instance-node-download-proxy-config-error"
                                class="mt-2 text-xs text-destructive"
                            >
                                {{
                                    t("settings.downloadProxy.configError", {
                                        detail: nodeProxy.configError,
                                    })
                                }}
                            </p>
                            <p
                                v-if="nodeProxy?.legacyConfig"
                                class="mt-2 text-xs text-muted-foreground"
                            >
                                {{ t("settings.downloadProxy.legacyHint") }}
                            </p>
                            <p
                                v-if="nodeProxyTest"
                                data-testid="instance-node-download-proxy-test-result"
                                class="mt-2 text-xs"
                            >
                                <template v-if="nodeProxyTest.result === 'direct'">
                                    {{ t("settings.downloadProxy.testDirect") }}
                                </template>
                                <template v-else>
                                    {{
                                        t("settings.downloadProxy.testReachable", {
                                            status: nodeProxyTest.httpStatus ?? "—",
                                            ms: nodeProxyTest.elapsedMs,
                                        })
                                    }}
                                </template>
                            </p>
                            <p
                                v-if="nodeProxyTestCause"
                                data-testid="instance-node-download-proxy-test-error"
                                class="mt-2 text-xs text-destructive"
                            >
                                {{
                                    t("settings.downloadProxy.testFailed", {
                                        code: "NODE_PROXY_TEST_FAILED",
                                    })
                                }}
                            </p>

                            <form
                                class="mt-3 grid gap-2 text-xs sm:grid-cols-2"
                                data-testid="instance-node-download-proxy-form"
                                @submit.prevent="saveNodeProxyEntry"
                            >
                                <label class="grid gap-1">
                                    <span class="text-muted-foreground">
                                        {{ t("settings.downloadProxy.entryKey") }}
                                    </span>
                                    <input
                                        v-model="nodeProxyEntry.proxyKey"
                                        class="rounded-md border border-border bg-background px-2 py-1 font-mono"
                                        data-testid="instance-node-download-proxy-key"
                                        required
                                    />
                                </label>
                                <label class="grid gap-1">
                                    <span class="text-muted-foreground">
                                        {{ t("settings.downloadProxy.entryUrl") }}
                                    </span>
                                    <input
                                        v-model="nodeProxyEntry.url"
                                        class="rounded-md border border-border bg-background px-2 py-1 font-mono"
                                        data-testid="instance-node-download-proxy-url"
                                        required
                                    />
                                </label>
                                <label class="grid gap-1">
                                    <span class="text-muted-foreground">
                                        {{ t("settings.downloadProxy.entryCredential") }}
                                    </span>
                                    <select
                                        v-model="nodeProxyEntry.credentialId"
                                        class="rounded-md border border-border bg-background px-2 py-1"
                                        data-testid="instance-node-download-proxy-credential"
                                    >
                                        <option value="">
                                            {{ t("settings.downloadProxy.credentialNone") }}
                                        </option>
                                        <option
                                            v-for="credential in credentialOptions"
                                            :key="credential.id"
                                            :value="credential.id"
                                        >
                                            {{
                                                credential.kind === "key_pair"
                                                    ? `${credential.label} · ${t("settings.downloadProxy.credentialKeyPair")}`
                                                    : `${credential.label} · ${t("settings.downloadProxy.credentialTokenUnsupported")}`
                                            }}
                                        </option>
                                    </select>
                                </label>
                                <label class="grid gap-1">
                                    <span class="text-muted-foreground">
                                        {{ t("settings.downloadProxy.entryNoProxy") }}
                                    </span>
                                    <input
                                        v-model="nodeProxyEntry.noProxy"
                                        class="rounded-md border border-border bg-background px-2 py-1 font-mono"
                                        data-testid="instance-node-download-proxy-no-proxy"
                                    />
                                </label>
                                <div class="sm:col-span-2">
                                    <Button
                                        type="submit"
                                        size="sm"
                                        data-testid="instance-node-download-proxy-save"
                                        :disabled="nodeProxySubmitting"
                                    >
                                        {{ t("settings.downloadProxy.entrySubmit") }}
                                    </Button>
                                </div>
                            </form>
                        </section>
                    </CardContent>
                </Card>

                <InstanceMcpCatalogSection
                    :servers="servers"
                    :runtime-installed="nodeRuntimeInstalled"
                    :runtime-version="nodeRuntime?.probedVersion ?? nodeRuntime?.version ?? null"
                    :runtime-installed-bytes="nodeRuntime?.installedBytes ?? 0"
                    :runtime-busy="nodeRuntimeBusy || nodeRuntimeSubmitting"
                    @added="load"
                />

                <div
                    v-if="loading"
                    data-testid="instance-mcp-loading"
                    class="space-y-2"
                    aria-busy="true"
                >
                    <Skeleton v-for="row in 3" :key="row" class="h-11 w-full rounded-md" />
                </div>

                <Empty v-else-if="!servers.length && !loadCause" data-testid="instance-mcp-empty">
                    <EmptyHeader>
                        <EmptyMedia variant="icon">
                            <Plug class="size-4" aria-hidden="true" />
                        </EmptyMedia>
                        <EmptyTitle>{{
                            t("settings.instanceResources.mcp.emptyTitle")
                        }}</EmptyTitle>
                    </EmptyHeader>
                    <EmptyContent>
                        <Button data-testid="instance-mcp-empty-create" @click="openCreate">
                            <Plus class="size-4" aria-hidden="true" />
                            {{ t("settings.instanceResources.mcp.emptyCta") }}
                        </Button>
                    </EmptyContent>
                </Empty>

                <Card v-else-if="servers.length">
                    <CardContent class="pt-4">
                        <div class="overflow-x-auto">
                            <table
                                class="w-full text-left text-sm"
                                data-testid="instance-mcp-table"
                            >
                                <thead class="text-xs text-muted-foreground">
                                    <tr>
                                        <th class="py-1.5">
                                            {{ t("settings.instanceResources.columnName") }}
                                        </th>
                                        <th class="py-1.5">
                                            {{
                                                t("settings.instanceResources.mcp.columnTransport")
                                            }}
                                        </th>
                                        <th class="py-1.5">
                                            {{ t("settings.instanceResources.mcp.columnUrl") }}
                                        </th>
                                        <th class="py-1.5">
                                            {{ t("settings.instanceResources.mcp.columnTools") }}
                                        </th>
                                        <th class="py-1.5">
                                            {{
                                                t("settings.instanceResources.mcp.columnCredential")
                                            }}
                                        </th>
                                        <th class="py-1.5 text-right">
                                            {{ t("settings.instanceResources.columnActions") }}
                                        </th>
                                    </tr>
                                </thead>
                                <tbody>
                                    <tr
                                        v-for="server in servers"
                                        :key="server.id"
                                        :data-testid="`instance-mcp-row-${server.id}`"
                                        class="border-t border-border"
                                    >
                                        <td class="py-2">
                                            <div class="flex flex-wrap items-center gap-1.5">
                                                <span class="font-medium">{{ server.name }}</span>
                                                <Badge
                                                    v-if="!server.enabled"
                                                    variant="outline"
                                                    class="font-normal"
                                                >
                                                    {{
                                                        t("settings.instanceResources.mcp.disabled")
                                                    }}
                                                </Badge>
                                                <ResourceDetailLink
                                                    resource-id="mcp"
                                                    layer="INSTANCE"
                                                    :pk="server.id"
                                                    :name="server.name"
                                                    :test-id="`instance-mcp-detail-${server.id}`"
                                                />
                                            </div>
                                        </td>
                                        <td class="py-2 text-xs text-muted-foreground">
                                            {{ transportLabel(server.transport) }}
                                        </td>
                                        <td
                                            class="max-w-xs truncate py-2 font-mono text-xs text-muted-foreground"
                                            :title="server.url ?? ''"
                                        >
                                            {{ server.url ?? "—" }}
                                        </td>
                                        <td class="py-2 text-xs text-muted-foreground">
                                            {{ toolsLabel(server) }}
                                        </td>
                                        <td
                                            class="max-w-40 truncate py-2 text-xs text-muted-foreground"
                                        >
                                            <div class="flex flex-wrap items-center gap-1">
                                                <span class="truncate">
                                                    {{ credentialLabel(server.credentialId) }}
                                                </span>
                                                <ResourceDetailLink
                                                    v-if="server.credentialId"
                                                    resource-id="credentials"
                                                    layer="INSTANCE"
                                                    :pk="server.credentialId"
                                                    :name="credentialLabel(server.credentialId)"
                                                    :test-id="`instance-mcp-credential-detail-${server.id}`"
                                                />
                                            </div>
                                        </td>
                                        <td class="py-2 text-right">
                                            <div class="flex items-center justify-end gap-1">
                                                <Badge
                                                    v-if="probeState(server)"
                                                    :variant="probeVariant(server)"
                                                    class="font-normal"
                                                    :title="probeTitle(server)"
                                                >
                                                    {{ probeLabel(server) }}
                                                </Badge>
                                                <Button
                                                    variant="ghost"
                                                    size="icon-sm"
                                                    :data-testid="`instance-mcp-probe-${server.id}`"
                                                    :title="probeTitle(server)"
                                                    :disabled="probingId === server.id"
                                                    @click="runProbe(server)"
                                                >
                                                    <Loader2
                                                        v-if="probingId === server.id"
                                                        class="size-3.5"
                                                        aria-hidden="true"
                                                    />
                                                    <Radar
                                                        v-else
                                                        class="size-3.5"
                                                        aria-hidden="true"
                                                    />
                                                </Button>
                                                <Button
                                                    variant="ghost"
                                                    size="icon-sm"
                                                    :data-testid="`instance-mcp-edit-${server.id}`"
                                                    :title="
                                                        t('settings.instanceResources.mcp.edit')
                                                    "
                                                    @click="openEdit(server)"
                                                >
                                                    <Pencil class="size-3.5" aria-hidden="true" />
                                                </Button>
                                                <Button
                                                    variant="ghost"
                                                    size="icon-sm"
                                                    :data-testid="`instance-mcp-delete-${server.id}`"
                                                    :title="t('settings.instanceResources.delete')"
                                                    @click="deleteTarget = server"
                                                >
                                                    <Trash2 class="size-3.5" aria-hidden="true" />
                                                </Button>
                                            </div>
                                        </td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>
                    </CardContent>
                </Card>
            </template>

            <InstanceMcpFormDialog
                v-if="canManage"
                v-model:open="formOpen"
                :mode="formMode"
                :initial="editing"
                :credentials="credentialOptions"
                :submitting="submitting"
                :error="actionError"
                @save="saveForm"
            />

            <AlertDialog
                v-if="canManage"
                :open="deleteTarget !== null"
                @update:open="(open) => !open && (deleteTarget = null)"
            >
                <AlertDialogContent data-testid="instance-mcp-delete-dialog">
                    <AlertDialogHeader>
                        <AlertDialogTitle>
                            {{ t("settings.instanceResources.mcp.deleteTitle") }}
                        </AlertDialogTitle>
                        <AlertDialogDescription>
                            {{
                                t("settings.instanceResources.mcp.deleteBody", {
                                    name: deleteTarget?.name ?? "",
                                })
                            }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="instance-mcp-delete-cancel">
                            {{ t("settings.instanceResources.cancel") }}
                        </AlertDialogCancel>
                        <Button
                            variant="destructive"
                            data-testid="instance-mcp-delete-confirm"
                            :disabled="submitting"
                            @click="confirmDelete"
                        >
                            {{ t("settings.instanceResources.delete") }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>

            <AlertDialog
                v-if="canManage"
                :open="nodeRuntimeInstallConfirmOpen"
                @update:open="(open) => (nodeRuntimeInstallConfirmOpen = open)"
            >
                <AlertDialogContent data-testid="instance-node-runtime-install-dialog">
                    <AlertDialogHeader>
                        <AlertDialogTitle>Node.js</AlertDialogTitle>
                        <AlertDialogDescription>
                            {{ t("settings.mcpCatalog.confirmBody") }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <dl class="grid grid-cols-[7rem_1fr] gap-x-3 gap-y-1 text-xs">
                        <dt class="text-muted-foreground">
                            {{ t("settings.mcpCatalog.version") }}
                        </dt>
                        <dd class="font-mono">
                            {{ nodeRuntime?.version ?? "—" }}
                        </dd>
                        <dt class="text-muted-foreground">
                            {{ t("settings.importSize") }}
                        </dt>
                        <dd>{{ formatFileSize(nodeRuntime?.downloadBytes ?? 0) }}</dd>
                        <dt class="text-muted-foreground">PATH</dt>
                        <dd>
                            <code>{{ nodeRuntime?.pathIsolated ?? "—" }}</code>
                        </dd>
                        <dt class="text-muted-foreground">installDir</dt>
                        <dd class="break-all font-mono">
                            {{ nodeRuntime?.installDir ?? "—" }}
                        </dd>
                    </dl>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="instance-node-runtime-install-cancel">
                            {{ t("settings.mcpCatalog.cancel") }}
                        </AlertDialogCancel>
                        <Button
                            data-testid="instance-node-runtime-install-confirm"
                            :disabled="nodeRuntimeSubmitting"
                            @click="installNodeRuntime"
                        >
                            {{ t("settings.mcpCatalog.confirmAdd") }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>

            <AlertDialog
                v-if="canManage"
                :open="nodeRuntimeUninstallConfirmOpen"
                @update:open="(open) => (nodeRuntimeUninstallConfirmOpen = open)"
            >
                <AlertDialogContent data-testid="instance-node-runtime-uninstall-dialog">
                    <AlertDialogHeader>
                        <AlertDialogTitle>
                            {{ t("settings.instanceResources.delete") }} Node.js
                        </AlertDialogTitle>
                        <AlertDialogDescription class="break-all font-mono">
                            {{ nodeRuntime?.installDir ?? "—" }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="instance-node-runtime-uninstall-cancel">
                            {{ t("settings.mcpCatalog.cancel") }}
                        </AlertDialogCancel>
                        <Button
                            variant="destructive"
                            data-testid="instance-node-runtime-uninstall-confirm"
                            :disabled="nodeRuntimeSubmitting"
                            @click="uninstallNodeRuntime"
                        >
                            {{ t("settings.instanceResources.delete") }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>
        </template>
    </section>
</template>
