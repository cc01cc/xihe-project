<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { Info, Plug, Plus } from "@lucide/vue";

import { useAuthStore } from "../../stores/auth";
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
import InstanceMcpNodeRuntimeCard from "./InstanceMcpNodeRuntimeCard.vue";
import InstanceMcpServerTable from "./InstanceMcpServerTable.vue";
import { createInstanceMcpLabels } from "./instanceMcpLabels";
import { useInstanceMcpRuntime } from "./useInstanceMcpRuntime";
import type { InstanceMcpFormPayload } from "./instanceMcpForm";
import { Button } from "../ui/button";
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

/**
 *  · 实例「MCP」工具页（资源区 · 工具组）。
 *
 * <p>权限：五个端点都要求 `cap:instance:admin`，GET 也不例外；非管理员不取数、不渲染管理面。</p>
 * <p>动作：列表 / 注册 / 编辑 / 删除 / 探测；名称是资源身份，注册后不可改名。</p>
 */
const t = useT();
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

const runtime = useInstanceMcpRuntime({ canManage, credentialOptions });
const {
    nodeRuntime,
    nodeRuntimeCause,
    nodeRuntimeLoading,
    nodeRuntimeSubmitting,
    nodeRuntimeInstalled,
    nodeRuntimeBusy,
    nodeProxy,
    nodeProxyCause,
    loadNodeRuntime,
    loadNodeProxy,
} = runtime;
const labels = createInstanceMcpLabels(widenTranslate(t), credentialOptions, probeResults);

const countLabel = computed(() =>
    t("settings.instanceResources.mcp.count", { count: servers.value.length }),
);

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
                    v-if="actionError && !formOpen"
                    data-testid="instance-mcp-action-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ actionError }}
                </p>

                <InstanceMcpNodeRuntimeCard :runtime="runtime" :credentials="credentialOptions" />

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

                <InstanceMcpServerTable
                    v-else
                    :servers="servers"
                    :probing-id="probingId"
                    :labels="labels"
                    @edit="openEdit"
                    @remove="deleteTarget = $event"
                    @probe="runProbe"
                />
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
        </template>
    </section>
</template>
