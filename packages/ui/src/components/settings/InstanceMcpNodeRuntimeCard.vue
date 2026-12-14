<script setup lang="ts">
import { computed } from "vue";
import { Download, HardDrive, RefreshCw, Trash2 } from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";

import { formatFileSize } from "../../lib/fileSize";
import { validateField } from "../../lib/formValidation";
import { humanizeTechnicalToken } from "../../lib/settingsDisplayLabels";
import type { InstanceCredential } from "../../services/instanceResources";
import type { NodeProxyMode, useInstanceMcpRuntime } from "./useInstanceMcpRuntime";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import { Card, CardContent } from "../ui/card";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "../ui/collapsible";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";
import type { I18nKey } from "@/i18n/generated/I18nKey";
import { useT, type TranslateParams } from "@/i18n/useT";

const props = defineProps<{
    runtime: ReturnType<typeof useInstanceMcpRuntime>;
    credentials: InstanceCredential[];
}>();

const t = useT();
/**
 * The same rules the shared validator exposes: the submit button stays disabled while any
 * entry field is invalid, so a bad registry key or a non-http URL never reaches CP.
 */
const nodeProxyEntryValid = computed(() => {
    const key = validateField("instance.nodeProxyKey", nodeProxyEntry.value.proxyKey);
    const url = validateField("instance.nodeProxyUrl", nodeProxyEntry.value.url);
    const noProxy = validateField("instance.nodeProxyNoProxy", nodeProxyEntry.value.noProxy);
    return key.valid && url.valid && noProxy.valid;
});
const {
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
} = props.runtime;
const credentialOptions = computed(() => props.credentials);
const NODE_PROXY_MODES = ["system", "custom", "direct"] as const;
type StripI18nPrefix<K extends string, P extends string> = K extends `${P}${infer R}` ? R : never;
/**
 * 后缀联合**从 `I18nKey` 推导**：新增一条 `nodeRuntime.*` 文案会自动进联合；少一条则模板字面量
 * 不再收窄成 `I18nKey` —— 表与文案因此不会各自漂移。
 */
type NodeRuntimeCopySuffix = StripI18nPrefix<
    Extract<I18nKey, `settings.instanceResources.mcp.nodeRuntime.${string}`>,
    "settings.instanceResources.mcp.nodeRuntime."
>;
const NODE_RUNTIME_STATE_KEYS: Record<string, NodeRuntimeCopySuffix> = {
    not_installed: "stateNotInstalled",
    downloading: "stateDownloading",
    verifying: "stateVerifying",
    installing: "stateInstalling",
    installed: "stateInstalled",
    invalid: "stateInvalid",
    failed: "stateFailed",
};
const NODE_RUNTIME_SOURCE_KEYS: Record<string, NodeRuntimeCopySuffix> = {
    official: "sourceOfficial",
    mirror: "sourceMirror",
};
const NODE_RUNTIME_ERROR_KEYS: Record<string, NodeRuntimeCopySuffix> = {
    NODE_RUNTIME_MISSING: "errorMissing",
    NODE_RUNTIME_INSTALL_BUSY: "errorInstallBusy",
    NODE_RUNTIME_DOWNLOAD_FAILED: "errorDownloadFailed",
    NODE_RUNTIME_CHECKSUM_MISMATCH: "errorChecksumMismatch",
    NODE_RUNTIME_ARCHIVE_INVALID: "errorArchiveInvalid",
    NODE_RUNTIME_PROBE_FAILED: "errorProbeFailed",
    NODE_RUNTIME_UNINSTALL_FAILED: "errorUninstallFailed",
    NODE_RUNTIME_COMMAND_UNSUPPORTED: "errorCommandUnsupported",
};
const nodeRuntimeCopy = (key: NodeRuntimeCopySuffix, params?: TranslateParams) =>
    t(`settings.instanceResources.mcp.nodeRuntime.${key}`, params ?? {});

const nodeRuntimeStateLabel = computed(() => {
    const raw = nodeRuntimeState.value;
    const key = NODE_RUNTIME_STATE_KEYS[raw];
    return key
        ? nodeRuntimeCopy(key)
        : nodeRuntimeCopy("stateUnknown", { value: humanizeTechnicalToken(raw) });
});
const nodeRuntimeSourceLabel = computed(() => {
    const raw = nodeRuntime.value?.sourceKind ?? "";
    if (!raw) return "—";
    const key = NODE_RUNTIME_SOURCE_KEYS[raw.toLowerCase()];
    return key
        ? nodeRuntimeCopy(key)
        : nodeRuntimeCopy("sourceUnknown", { value: humanizeTechnicalToken(raw) });
});
const nodeRuntimePathLabel = computed(() => {
    if (nodeRuntime.value?.pathIsolated === true) return nodeRuntimeCopy("pathIsolated");
    if (nodeRuntime.value?.pathIsolated === false) return nodeRuntimeCopy("pathNotIsolated");
    return "—";
});
const nodeRuntimeErrorCopy = computed(() => {
    const code = nodeRuntime.value?.errorCode;
    if (!code) return "";
    const key = NODE_RUNTIME_ERROR_KEYS[code];
    return key ? nodeRuntimeCopy(key) : nodeRuntimeCopy("errorUnknown", { code });
});
const nodeRuntimeTechnicalDetail = computed(() => {
    const code = nodeRuntime.value?.errorCode;
    if (!code) return "";
    const detail = nodeRuntime.value?.errorDetail?.trim();
    return detail ? `${code}: ${detail}` : code;
});

function credentialLabel(credentialId: string | null): string {
    if (!credentialId) return t("settings.instanceResources.mcp.credentialUnbound");
    const match = credentialOptions.value.find((option) => option.id === credentialId);
    return match ? match.label : t("settings.instanceResources.mcp.credentialBound");
}

function proxyModeLabel(mode: (typeof NODE_PROXY_MODES)[number]): string {
    if (mode === "system") return t("settings.downloadProxy.modeSystem");
    if (mode === "direct") return t("settings.downloadProxy.modeDirect");
    return t("settings.downloadProxy.modeCustom");
}

function proxyModeHint(mode: (typeof NODE_PROXY_MODES)[number]): string {
    if (mode === "system") return t("settings.downloadProxy.modeSystemHint");
    if (mode === "direct") return t("settings.downloadProxy.modeDirectHint");
    return t("settings.downloadProxy.modeCustomHint");
}

const nodeProxyScopeSummary = computed(() => {
    const view = nodeProxy.value;
    if (!view) return "";
    if (nodeProxyPersistedMode.value === "system") {
        return view.environment && view.environment !== "none"
            ? t("settings.downloadProxy.systemResolved", { environment: view.environment })
            : t("settings.downloadProxy.systemUnconfigured");
    }
    if (nodeProxyPersistedMode.value === "direct") return t("settings.downloadProxy.directBypass");
    if (view.host) {
        return t("settings.downloadProxy.customResolved", {
            endpoint: nodeProxyEndpoint(view),
            credential: view.credentialId
                ? credentialLabel(view.credentialId)
                : t("settings.downloadProxy.credentialNone"),
        });
    }
    return t("settings.downloadProxy.customUnset");
});
const nodeProxyPersistedMode = computed<NodeProxyMode>(() => {
    const selection = nodeProxy.value?.instanceDefaultSelection ?? nodeProxy.value?.selection;
    if (selection === "direct") return "direct";
    if (typeof selection === "string" && selection.startsWith("proxy:")) return "custom";
    return "system";
});
const nodeProxyModeChanged = computed(
    () => nodeProxy.value !== null && nodeProxyMode.value !== nodeProxyPersistedMode.value,
);
</script>

<template>
    <p
        v-if="nodeRuntimeCause"
        data-testid="instance-node-runtime-load-error"
        class="flex items-center justify-between gap-2 rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
        role="alert"
    >
        <span class="min-w-0 break-words">{{ nodeRuntimeActionFailure.copy }}</span>
        <Button variant="ghost" size="sm" @click="loadNodeRuntime()">
            {{ t("settings.errorSurface.retry") }}
        </Button>
        <Collapsible
            v-if="nodeRuntimeActionFailure.code || nodeRuntimeActionFailure.technicalDetail"
            class="w-full"
        >
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="text-xs text-muted-foreground underline underline-offset-2"
                    data-testid="instance-node-runtime-action-error-detail-toggle"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <pre
                    class="mt-1 max-h-32 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                    data-testid="instance-node-runtime-action-error-detail"
                    >{{
                        [nodeRuntimeActionFailure.code, nodeRuntimeActionFailure.technicalDetail]
                            .filter(Boolean)
                            .join(": ")
                    }}</pre>
            </CollapsibleContent>
        </Collapsible>
    </p>

    <Card data-testid="instance-node-runtime">
        <CardContent class="space-y-3 pt-4">
            <div class="flex flex-wrap items-start justify-between gap-3">
                <div class="min-w-0">
                    <div class="flex flex-wrap items-center gap-2">
                        <HardDrive class="size-4 text-muted-foreground" aria-hidden="true" />
                        <span class="text-sm font-medium">Node.js</span>
                        <Badge
                            :variant="nodeRuntimeVariant"
                            class="font-mono font-normal"
                            data-testid="instance-node-runtime-state"
                        >
                            {{ nodeRuntimeStateLabel }}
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
                        <Loader2 v-if="nodeRuntimeLoading" class="size-3.5" aria-hidden="true" />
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
                <div class="flex items-center justify-between text-xs text-muted-foreground">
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
                    {{ nodeRuntimeCopy("labelDownloadSize") }}
                </dt>
                <dd>{{ formatFileSize(nodeRuntime?.downloadBytes ?? 0) }}</dd>
                <dt class="text-muted-foreground">
                    {{ nodeRuntimeCopy("labelRuntimeVersion") }}
                </dt>
                <dd class="break-all font-mono">
                    {{ nodeRuntime?.probedVersion ?? nodeRuntime?.version ?? "—" }}
                </dd>
                <dt class="text-muted-foreground">
                    {{ nodeRuntimeCopy("labelPathIsolation") }}
                </dt>
                <dd>{{ nodeRuntimePathLabel }}</dd>
                <dt class="text-muted-foreground">
                    {{ nodeRuntimeCopy("labelInstallDir") }}
                </dt>
                <dd class="break-all font-mono">{{ nodeRuntime?.installDir ?? "—" }}</dd>
                <dt class="text-muted-foreground">
                    {{ nodeRuntimeCopy("labelExecutable") }}
                </dt>
                <dd class="break-all font-mono">{{ nodeRuntime?.executablePath ?? "—" }}</dd>
                <dt class="text-muted-foreground">{{ nodeRuntimeCopy("labelSource") }}</dt>
                <dd class="break-all font-mono">
                    {{ nodeRuntimeSourceLabel }}
                    ·
                    {{ nodeRuntime?.source ?? "—" }}
                </dd>
                <dt class="text-muted-foreground">
                    {{ nodeRuntimeCopy("labelInstalledBytes") }}
                </dt>
                <dd>{{ formatFileSize(nodeRuntime?.installedBytes ?? 0) }}</dd>
            </dl>

            <div
                v-if="nodeRuntime?.errorCode"
                data-testid="instance-node-runtime-error"
                class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                role="alert"
            >
                <p>{{ nodeRuntimeErrorCopy }}</p>
                <Collapsible v-if="nodeRuntimeTechnicalDetail">
                    <CollapsibleTrigger as-child>
                        <button
                            type="button"
                            class="mt-1 text-xs text-muted-foreground underline underline-offset-2"
                            data-testid="instance-node-runtime-error-detail-toggle"
                        >
                            {{ t("errors.technicalDetail") }}
                        </button>
                    </CollapsibleTrigger>
                    <CollapsibleContent>
                        <pre
                            class="mt-1 max-h-32 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                            data-testid="instance-node-runtime-error-detail-body"
                            >{{ nodeRuntimeTechnicalDetail }}</pre>
                    </CollapsibleContent>
                </Collapsible>
            </div>

            <section
                data-testid="instance-node-download-proxy"
                class="rounded-md border border-border p-3"
            >
                <div class="flex flex-wrap items-start justify-between gap-2">
                    <div class="min-w-0">
                        <p class="text-xs font-medium">{{ t("settings.downloadProxy.title") }}</p>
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
                        <Loader2 v-if="nodeProxySubmitting" class="size-3.5" aria-hidden="true" />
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
                <div
                    v-if="nodeProxy"
                    data-testid="instance-node-download-proxy-effective"
                    class="mt-3 rounded-md bg-muted/40 px-3 py-2 text-xs"
                >
                    <div class="flex flex-wrap items-baseline gap-x-2 gap-y-1">
                        <span class="text-muted-foreground">
                            {{ t("settings.downloadProxy.effective") }}
                        </span>
                        <span
                            class="font-medium"
                            data-testid="instance-node-download-proxy-effective-mode"
                        >
                            {{ proxyModeLabel(nodeProxyPersistedMode) }}
                        </span>
                        <span class="text-muted-foreground">·</span>
                        <span data-testid="instance-node-download-proxy-effective-source">
                            {{ nodeProxySourceLabel(nodeProxy.source) }}
                        </span>
                        <span
                            v-if="nodeProxyModeChanged"
                            data-testid="instance-node-download-proxy-unsaved"
                            class="rounded bg-background px-1.5 py-0.5 ring-1 ring-border ring-inset text-muted-foreground"
                        >
                            {{
                                t("settings.downloadProxy.unsavedSelection", {
                                    mode: proxyModeLabel(nodeProxyMode),
                                })
                            }}
                        </span>
                    </div>
                    <p
                        class="mt-1 text-muted-foreground"
                        data-testid="instance-node-download-proxy-effective-summary"
                    >
                        {{ nodeProxyScopeSummary }}
                    </p>
                </div>
                <fieldset
                    v-if="nodeProxy"
                    class="mt-3 grid gap-2 sm:grid-cols-3"
                    data-testid="instance-node-download-proxy-modes"
                >
                    <legend class="sr-only">
                        {{ t("settings.downloadProxy.modeLabel") }}
                    </legend>
                    <label
                        v-for="mode in NODE_PROXY_MODES"
                        :key="mode"
                        class="flex cursor-pointer items-start gap-2 rounded-md border border-border px-2 py-2 text-xs"
                        :class="
                            nodeProxyMode === mode
                                ? 'border-primary/60 bg-primary/5'
                                : 'hover:bg-muted'
                        "
                    >
                        <input
                            type="radio"
                            name="instance-node-download-proxy-mode"
                            class="mt-0.5"
                            :value="mode"
                            :checked="nodeProxyMode === mode"
                            :disabled="nodeProxySubmitting"
                            :data-testid="`instance-node-download-proxy-mode-${mode}`"
                            @change="selectNodeProxyMode(mode)"
                        />
                        <span class="min-w-0">
                            <span class="block font-medium">{{ proxyModeLabel(mode) }}</span>
                            <span class="mt-0.5 block text-muted-foreground">
                                {{ proxyModeHint(mode) }}
                            </span>
                        </span>
                    </label>
                </fieldset>
                <dl v-if="nodeProxy" class="mt-2 grid grid-cols-[7rem_1fr] gap-x-3 gap-y-1 text-xs">
                    <dt class="text-muted-foreground">{{ t("settings.downloadProxy.source") }}</dt>
                    <dd data-testid="instance-node-download-proxy-source">
                        {{ nodeProxySourceLabel(nodeProxy.source) }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.downloadProxy.endpoint") }}
                    </dt>
                    <dd class="break-all font-mono">{{ nodeProxyEndpoint(nodeProxy) }}</dd>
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
                            nodeProxy.noProxy?.length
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
                    {{ t("settings.downloadProxy.testFailed", { code: "NODE_PROXY_TEST_FAILED" }) }}
                </p>

                <form
                    v-if="nodeProxyMode === 'custom'"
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
                            data-form-field="instance.nodeProxyKey"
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
                            data-form-field="instance.nodeProxyUrl"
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
                            data-form-field="instance.nodeProxyCredential"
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
                            data-form-field="instance.nodeProxyNoProxy"
                            class="rounded-md border border-border bg-background px-2 py-1 font-mono"
                            data-testid="instance-node-download-proxy-no-proxy"
                        />
                    </label>
                    <div class="sm:col-span-2">
                        <div class="flex flex-wrap items-center gap-2">
                            <Button
                                type="submit"
                                size="sm"
                                data-testid="instance-node-download-proxy-save"
                                :disabled="nodeProxySubmitting || !nodeProxyEntryValid"
                            >
                                {{ t("settings.downloadProxy.entrySubmit") }}
                            </Button>
                        </div>
                    </div>
                </form>
            </section>
        </CardContent>
    </Card>

    <AlertDialog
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
                <dt class="text-muted-foreground">{{ t("settings.mcpCatalog.version") }}</dt>
                <dd class="font-mono">{{ nodeRuntime?.version ?? "—" }}</dd>
                <dt class="text-muted-foreground">{{ t("settings.importSize") }}</dt>
                <dd>{{ formatFileSize(nodeRuntime?.downloadBytes ?? 0) }}</dd>
                <dt class="text-muted-foreground">PATH</dt>
                <dd>
                    <code>{{ nodeRuntime?.pathIsolated ?? "—" }}</code>
                </dd>
                <dt class="text-muted-foreground">installDir</dt>
                <dd class="break-all font-mono">{{ nodeRuntime?.installDir ?? "—" }}</dd>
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
