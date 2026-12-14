import { computed, onBeforeUnmount, ref, type ComputedRef, type Ref } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { toast } from "vue-sonner";

import { request } from "../../composables/api";
import { normalizeNodeDownloadProxy } from "../../composables/api/nodeDownloadProxy";
import { logger } from "../../lib/logger";
import { presentCauseError } from "../../lib/errorMessages";
import type { InstanceCredential } from "../../services/instanceResources";

const NODE_RUNTIME_PATH = "/instance/mcp/runtimes/node";

export interface ManagedNodeRuntimeStatus {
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

export interface NodeDownloadProxyView {
    source: "instance" | "environment" | "direct" | string;
    selection: string | null;
    proxyKey: string | null;
    protocol: string | null;
    host: string | null;
    port: number | null;
    credentialId: string | null;
    noProxy: string[];
    environment: string | null;
    direct: boolean;
    instanceDefaultSelection: string | null;
    approvedProxyKeys: string[];
    allowDirect: boolean | null;
    revision: number;
    configError: string | null;
}

/**
 * 取一次下载代理视图并规范化：本文件三个入口（GET /proxy、PUT /proxy/entry、PUT /proxy）
 * 都按「字段必有」往下用，规范化集中在这一处，避免每个调用点各写一遍兜底（task-2322）。
 */
async function requestNodeProxy(input: string, init?: RequestInit): Promise<NodeDownloadProxyView> {
    return normalizeNodeDownloadProxy(await request<unknown>(input, init));
}
export interface NodeDownloadProxyTestResult {
    source: string;
    proxyKey: string | null;
    endpoint: string | null;
    result: string;
    httpStatus: number | null;
    elapsedMs: number;
    errorCode: string | null;
}

export type NodeProxyMode = "system" | "custom" | "direct";

export interface NodeProxyPolicyDraft {
    defaultSelection: NodeProxyMode;
    approvedProxyKeys: string[];
    allowDirect: boolean;
}

/**
 * 实例 MCP 的 Node 运行时与下载代理状态。面板只保留列表/表单职责；
 * 运行时卡片、安装/卸载确认与代理条目提交都走这里。
 */
export function useInstanceMcpRuntime(deps: {
    canManage: ComputedRef<boolean>;
    credentialOptions: Ref<InstanceCredential[]>;
}) {
    const t = useT();
    const runtimeT = useRuntimeT();

    const nodeRuntime = ref<ManagedNodeRuntimeStatus | null>(null);
    const nodeRuntimeCause = ref<unknown>(null);
    const nodeRuntimeLoading = ref(false);
    const nodeRuntimeSubmitting = ref(false);
    const nodeRuntimeInstallConfirmOpen = ref(false);
    const nodeRuntimeUninstallConfirmOpen = ref(false);
    const nodeProxy = ref<NodeDownloadProxyView | null>(null);
    const nodeProxyCause = ref<unknown>(null);
    const nodeProxySubmitting = ref(false);
    const nodeProxyMode = ref<NodeProxyMode>("system");
    const nodeProxyTest = ref<NodeDownloadProxyTestResult | null>(null);
    const nodeProxyTestCause = ref<unknown>(null);
    const nodeProxyEntry = ref({
        proxyKey: "",
        url: "http://",
        credentialId: "",
        noProxy: "",
    });
    let nodeRuntimePollTimer: ReturnType<typeof setInterval> | null = null;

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
    const nodeRuntimeActionFailure = computed(() =>
        presentCauseError(
            runtimeT,
            nodeRuntimeCause.value,
            t("settings.instanceResources.actionFailed"),
        ),
    );

    function nodeProxySourceLabel(source: string): string {
        if (source === "instance") return t("settings.downloadProxy.sourceInstance");
        if (source === "environment") return t("settings.downloadProxy.sourceEnvironment");
        return t("settings.downloadProxy.sourceDirect");
    }

    function nodeProxyEndpoint(view: NodeDownloadProxyView): string {
        return view.host ? `${view.host}${view.port ? `:${view.port}` : ""}` : "—";
    }

    function modeFromSelection(selection: string | null | undefined): NodeProxyMode {
        if (selection === "direct") return "direct";
        if (typeof selection === "string" && selection.startsWith("proxy:")) return "custom";
        return "system";
    }

    async function loadNodeRuntime(quiet = false): Promise<void> {
        if (!deps.canManage.value) return;
        if (!quiet) nodeRuntimeLoading.value = true;
        if (!quiet) nodeRuntimeCause.value = null;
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

    async function loadNodeProxy(): Promise<void> {
        if (!deps.canManage.value) return;
        nodeProxyCause.value = null;
        try {
            // 先规范化再往下用：视图与下面的 entry 装配都按「字段必有」写，直接吃原始载荷会在
            // 字段缺失时于渲染期抛 `Cannot read properties of undefined`（task-2322）。
            nodeProxy.value = await requestNodeProxy(`${NODE_RUNTIME_PATH}/proxy`);
            nodeProxyMode.value = modeFromSelection(
                nodeProxy.value.instanceDefaultSelection ?? nodeProxy.value.selection,
            );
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

    function capturedPolicy(): NodeProxyPolicyDraft {
        const view = nodeProxy.value;
        return {
            defaultSelection: nodeProxyMode.value,
            approvedProxyKeys: view?.approvedProxyKeys ?? [],
            allowDirect: view?.allowDirect ?? true,
        };
    }

    /**
     * Testing a custom entry is a candidate test; system/direct must test the saved decision.
     * Sending the form fields while the persisted mode is system/direct would silently exercise
     * the wrong egress, so only the custom mode carries a candidate body.
     */
    async function testNodeProxy(): Promise<void> {
        if (nodeProxySubmitting.value) return;
        nodeProxySubmitting.value = true;
        nodeProxyTest.value = null;
        nodeProxyTestCause.value = null;
        try {
            let body: Record<string, unknown> = {};
            if (nodeProxyMode.value === "custom") {
                const urlValue = nodeProxyEntry.value.url.trim();
                if (urlValue && urlValue !== "http://") {
                    const endpoint = parseProxyUrl(urlValue);
                    body = {
                        host: endpoint.host,
                        port: endpoint.port,
                        protocol: "http",
                        credentialId: nodeProxyEntry.value.credentialId || null,
                        noProxy: nodeProxyEntry.value.noProxy
                            .split(/[,\s]+/)
                            .map((value) => value.trim())
                            .filter(Boolean),
                    };
                }
            }
            nodeProxyTest.value = await request<NodeDownloadProxyTestResult>(
                `${NODE_RUNTIME_PATH}/proxy/test`,
                Object.keys(body).length
                    ? { method: "POST", body: JSON.stringify(body) }
                    : { method: "POST" },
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
            nodeProxy.value = await requestNodeProxy(`${NODE_RUNTIME_PATH}/proxy/entry`, {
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
            nodeProxyMode.value = "custom";
            const selection = nodeProxy.value?.instanceDefaultSelection;
            if (typeof selection === "string" && selection.startsWith("proxy:")) {
                nodeProxyEntry.value.proxyKey = selection.slice("proxy:".length);
            }
            toast.success(t("settings.downloadProxy.saved"));
        } catch (cause) {
            nodeProxyCause.value = cause;
        } finally {
            nodeProxySubmitting.value = false;
        }
    }

    async function selectNodeProxyMode(mode: NodeProxyMode): Promise<void> {
        if (mode === "custom") {
            if (!nodeProxy.value?.host) {
                nodeProxyEntry.value = {
                    proxyKey: nodeProxy.value?.proxyKey ?? "",
                    url: "http://",
                    credentialId: nodeProxy.value?.credentialId ?? "",
                    noProxy: nodeProxy.value?.noProxy.join(", ") ?? "",
                };
            }
            nodeProxyMode.value = "custom";
            return;
        }
        if (nodeProxySubmitting.value) return;
        const policy = capturedPolicy();
        if (mode === policy.defaultSelection) {
            nodeProxyMode.value = mode;
            return;
        }
        nodeProxySubmitting.value = true;
        nodeProxyCause.value = null;
        try {
            nodeProxy.value = await requestNodeProxy(`${NODE_RUNTIME_PATH}/proxy`, {
                method: "PUT",
                body: JSON.stringify({
                    defaultSelection: mode,
                    approvedProxyKeys: policy.approvedProxyKeys,
                    allowDirect: policy.allowDirect,
                }),
            });
            nodeProxyMode.value = mode;
            toast.success(t("settings.downloadProxy.saved"));
        } catch (cause) {
            nodeProxyCause.value = cause;
        } finally {
            nodeProxySubmitting.value = false;
        }
    }

    onBeforeUnmount(stopNodeRuntimePoll);

    return {
        nodeRuntime,
        nodeRuntimeCause,
        nodeRuntimeLoading,
        nodeRuntimeSubmitting,
        nodeRuntimeInstallConfirmOpen,
        nodeRuntimeUninstallConfirmOpen,
        nodeProxy,
        nodeProxyCause,
        nodeProxySubmitting,
        nodeProxyMode,
        nodeProxyTest,
        nodeProxyTestCause,
        nodeProxyEntry,
        nodeRuntimeState,
        nodeRuntimeBusy,
        nodeRuntimeInstalled,
        nodeRuntimeCanInstall,
        nodeRuntimeProgress,
        nodeRuntimeVariant,
        nodeRuntimeActionFailure,
        nodeProxySourceLabel,
        nodeProxyEndpoint,
        loadNodeRuntime,
        installNodeRuntime,
        uninstallNodeRuntime,
        loadNodeProxy,
        testNodeProxy,
        saveNodeProxyEntry,
        selectNodeProxyMode,
    };
}
