<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { useAuthStore } from "../../../stores/auth";
import { useSessionStore } from "../../../stores/session";
import { api, ApiError } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { clearTabWorkspace, writeTabWorkspace } from "../../../lib/workspaceContext";
import { workspacePath } from "../../../lib/routes";
import { workspaceDisplayDescription, workspaceDisplayName } from "../../../lib/workspaceName";
import {
    discloseHostPath as discloseHostPathFor,
    type HostPathPrincipal,
} from "../lib/hostPathDisclosure";
import WorkspaceConfigPanel from "../components/WorkspaceConfigPanel.vue";
import WorkspaceGovernanceLogPanel from "../components/WorkspaceGovernanceLogPanel.vue";
import WorkspaceMcpPanel from "../components/WorkspaceMcpPanel.vue";
import WorkspaceSkillsPanel from "../../../components/resources/WorkspaceSkillsPanel.vue";
import Input from "../../../components/ui/input/Input.vue";
import { Button } from "../../../components/ui/button";
import AlertDialog from "../../../components/ui/alert-dialog/AlertDialog.vue";
import AlertDialogContent from "../../../components/ui/alert-dialog/AlertDialogContent.vue";
import AlertDialogHeader from "../../../components/ui/alert-dialog/AlertDialogHeader.vue";
import AlertDialogTitle from "../../../components/ui/alert-dialog/AlertDialogTitle.vue";
import AlertDialogDescription from "../../../components/ui/alert-dialog/AlertDialogDescription.vue";
import AlertDialogFooter from "../../../components/ui/alert-dialog/AlertDialogFooter.vue";
import AlertDialogCancel from "../../../components/ui/alert-dialog/AlertDialogCancel.vue";
import WorkspaceTechnicalDetails from "../components/WorkspaceTechnicalDetails.vue";
import WorkspaceSettingsTabs from "../components/mobile/WorkspaceSettingsTabs.vue";

// 每工作区设置页。页签：配置 / MCP / 技能 / 审计 / 常规。
// 「成员」是一级页 /workspace/:id/members —— `?tab=members` 深链（书签/外部引用）重定向过去，不回落不 404。
// 配置层是**按工作区**的层（`?tab=config`）：写面只走
// `/workspaces/{workspaceId}/config/{domain}`；`lib/settingsIa.ts` 的全局设置层因此收窄为
// `Exclude<ConfigLayer, "workspace">` —— 全局设置仍三层，工作区层只在本页。
// MCP 与技能的**本工作区层**在本页；`credentials` / `knowledge` 与实例层、个人层留在资源区。
// 这两页签与 `/resources/{mcp,skills}?layer=WORKSPACE` 渲染同一批组件 ⇒ 只保留一处入口，
// 两侧的权限门必须一致（MCP 写面由面板 `readonly` 守，技能面板没有写面）。
// 不存在的 `?tab=` 值静默回落「常规」：这类链接来自书签/文档/外部引用，回落到可用页面比 404 更有用。
type SettingsTab = "config" | "mcp" | "skills" | "audit" | "general";

const route = useRoute(),
    router = useRouter(),
    auth = useAuthStore(),
    sessionStore = useSessionStore();
const t = useT();

const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());
const workspaceDisplayLabel = computed(() =>
    workspaceDisplayName(auth.workspace?.id, auth.workspace?.name, t("workspace.defaultName")),
);
const workspaceDisplayDescriptionText = computed(() =>
    workspaceDisplayDescription(
        auth.workspace?.description,
        t("workspace.overviewSeededDefaultDescription"),
    ),
);
/**
 * `mcp-settings` 只认 `workspace:admin`（WS_OWNER 含它），
 * **实例管理员不自动放行**。不能用 `auth.canManageWorkspace` —— 它把 `isAdmin` 也算进来；
 * 这里读 `/me/capabilities.workspaceAdminOf` 的显式列表，与 CP `AuthzContext.canWorkspaceAdmin`
 * 同一来源（实例绑定的 workspace:admin 会展开为成员工作区，裸 instance:admin 不会）。
 */
const canManageWorkspaceMcp = computed(() =>
    auth.capabilities.workspaceAdminOf.includes(workspaceId.value),
);

/**
 * 执行后端不直显原始值（`windows-mxc` / `direct_attach`）。
 * 首屏给已有的人话词条（`workspace.executionMode*`），原值随「技术详情」折叠。
 */
const executionModeLabel = computed(() => {
    const mode = auth.workspace?.executionMode ?? "";
    if (mode === "windows-mxc") return t("workspace.executionModeMxc");
    if (mode === "windows-host") return t("workspace.executionModeHost");
    if (mode === "docker") return t("workspace.executionModeDocker");
    return mode ? t("workspace.executionModeLegacy") : "—";
});

/**
 * 本页「物理目录」行必须读 `hostPath`，不能读 `storageRef`（= 工作区 UUID，
 * 见 `WorkspaceService:529`）：否则用户在设置页看到 `e005df0b-…`，
 * 环境页同一个工作区却写着另一条宿主路径（`h:/…/ws`）。
 *
 * <p>`GET /workspaces/{id}` 返回 `hostPath`（`WorkspaceController#toMap`，仅 owner/admin
 * 给值，其余人 null），前端解析进 `ApiWorkspace.hostPath`（`normalizeWorkspace`）。
 * 这里**必须与「环境」页同一套披露规则**（`lib/hostPathDisclosure`）—— 否则就是把
 * 环境页刻意对普通成员隐藏的宿主机路径从这里漏出去。</p>
 *
 * <p>`auth.workspace` 的缓存形态（sessionStorage `xihe-workspace`）只有 id/name/role，
 * 不带 `hostPath`；本页 `loadWorkspace()` 会 await `auth.selectWorkspace()` 真实拉一次
 * 工作区，所以 `hostPath` 在本页是可靠的。拿不到（null 安全投影 / 无权限）⇒ 整行不渲染，
 * **不留 `—` 让人以为是"路径暂时为空"**，更不在前端拼路径。</p>
 */
const hostPathPrincipal = computed<HostPathPrincipal>(() => ({
    userId: auth.user?.id,
    isInstanceAdmin: auth.isAdmin,
    ownerId: auth.workspace?.ownerId,
}));
const disclosedHostPath = computed(() =>
    discloseHostPathFor(auth.workspace?.hostPath, hostPathPrincipal.value),
);
const isSeededDefaultWorkspace = computed(() => {
    const path = disclosedHostPath.value?.replace(/\\/g, "/").replace(/\/+$/, "");
    return path?.endsWith("/workspaces/default") === true;
});

/** `?tab=` 的唯一解析口径（读与写都走它，避免两处各写一份白名单）。 */
function tabFromQuery(q: unknown): SettingsTab {
    if (q === "config" || q === "mcp" || q === "skills" || q === "audit") return q;
    return "general";
}
const activeTab = ref<SettingsTab>(tabFromQuery(route.query.tab));

// 外部 query 变化要能回到页面状态（深链、浏览器前进/后退、别人贴过来的链接）。
watch(
    () => route.query.tab,
    (q) => {
        // 成员是**一级页** —— ?tab=members 深链直接 replace 过去（设置页不留成员 tab，链接仍可用）。
        if (q === "members") {
            if (workspaceId.value) {
                void router.replace({
                    name: "workspace-members",
                    params: { workspaceId: workspaceId.value },
                });
            }
            return;
        }
        // ?tab=credentials|knowledge 没有指路条：`tabFromQuery` 对它们返回 "general"
        // ⇒ 静默回落，URL 保留原 query（不跳转、不报错）。
        const next = tabFromQuery(q);
        if (next !== activeTab.value) activeTab.value = next;
    },
    { immediate: true },
);

// 域段模式（/workspace/:id/settings/:domain）不在本页：域内页签「工具分类」没有宿主；
// ToolFacesView 本身与实例层入口不受影响。
const tabs = computed<{ key: SettingsTab; label: string }[]>(() => {
    const base: { key: SettingsTab; label: string }[] = [
        // 配置 tab 是**按工作区**的层（`ConfigLayer` 的 `workspace`），不是全局层。
        // 域清单不在这里：面板只渲染 `layer="workspace"`，域集由 `LAYER_DOMAINS` 交给它。
        { key: "config", label: t("workspace.settingsTabConfig") },
        // MCP 与技能的「本工作区」层（只这两项、只这一层）。
        // 它们不按角色过滤：MCP 的写面由面板的 `readonly` 门守，技能面板本身没有写面 ——
        // 两处都是「看得见但改不了」，不是「藏起来」。
        { key: "mcp", label: t("workspace.settingsTabMcp") },
        { key: "skills", label: t("workspace.settingsTabSkills") },
        // workspace governance log, read through the workspace audit API.
        { key: "audit", label: t("settings.workspaceAuditTitle") },
        { key: "general", label: t("workspace.settingsTabGeneral") },
    ];
    return base;
});

// 成员页自己按 canViewMembers 三态决定是否渲染面板；本页不承载成员语义。

const loadError = ref(""),
    loading = ref(false);

function switchTab(tab: SettingsTab) {
    if (activeTab.value === tab) return;
    activeTab.value = tab;
    // 页签切换**写回 URL**：只读 `?tab=` 而不写，会让「切到 MCP 后复制链接」打开常规页。
    // `general` 是默认页签，落 URL 时省略它（否则同一页有两个地址）。
    const { tab: _ignored, ...rest } = route.query;
    void router.push({ query: tab === "general" ? rest : { ...rest, tab } });
}

function goBackToWorkspace() {
    if (!workspaceId.value) return;
    void router.push(workspacePath(workspaceId.value));
}

async function loadWorkspace() {
    if (!workspaceId.value) {
        await router.replace({ name: "workbench-home" });
        return;
    }
    loading.value = true;
    loadError.value = "";
    try {
        await auth.selectWorkspace(workspaceId.value);
        // `selectWorkspace` 命中逐 tab 缓存时会**短路**（auth.ts:578-583），而缓存对象
        // 可能来自 `WorkspacePicker`（`GET /workspaces` 的列表项，不含特权 `hostPath`）⇒
        // 直接读 `auth.workspace.hostPath` 会对 owner 也恒 `undefined`，本页那一行就永远不出现。
        // 只在「缓存里根本没有这个字段」时补一次真实读取：有值 / 明确 `null`（CP 的安全投影）
        // 都不重复请求，也绝不用本地缓存去填服务端刻意抹掉的路径。
        if (auth.workspace?.hostPath === undefined) await auth.refreshWorkspace();
    } catch (cause) {
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_NOT_FOUND") {
            await router.replace({ name: "workbench-home" });
            return;
        }
        const message = cause instanceof Error ? cause.message : t("workspace.settingsLoadFailed");
        logger.error("Load workspace failed", cause);
        loadError.value = message;
        toast.error(message);
        return;
    } finally {
        loading.value = false;
    }
}

async function retryLoad() {
    await loadWorkspace();
}

// 常规编辑（OWNER）
const editName = ref(""),
    editDescription = ref(""),
    saving = ref(false),
    editError = ref("");

function startEdit() {
    editName.value = auth.workspace?.name ?? "";
    editDescription.value = auth.workspace?.description ?? "";
    editError.value = "";
}

async function handleSave() {
    const ws = auth.workspace;
    if (!ws || saving.value) return;
    saving.value = true;
    editError.value = "";
    try {
        const updated = await api.updateWorkspace(ws.id, {
            name: editName.value.trim() || undefined,
            description: editDescription.value.trim(),
        });
        auth.workspace = updated;
        writeTabWorkspace(updated);
        toast.success(t("workspace.settingsUpdated"));
    } catch (cause) {
        const message =
            cause instanceof ApiError ? cause.message : t("workspace.settingsSaveFailed");
        logger.error("Update workspace failed", cause);
        editError.value = message;
        toast.error(message);
    } finally {
        saving.value = false;
    }
}

// 删除（OWNER）：逻辑删除 + 名称确认，成功后回 workbench-home。
const confirmDeleteOpen = ref(false),
    deleteConfirmName = ref(""),
    deleting = ref(false),
    deleteError = ref("");

/**
 * destructive 确认按钮的 `disabled` 必须**由输入派生**，不能只在 `handleDelete()` 里拦。
 * 否则空名也能点，点下去才由 handler 报「请输入完整的工作区名称以确认删除」——
 * 键盘/读屏用户拿不到"还不能点"的先行信号（`disabled` 是 AT 与键盘都能读到的状态），
 * 指针用户则多一次无效点击。
 *
 * <p>判据与 handler **同一条**（`trim()` 后逐字相等）+ 额外要求工作区名非空 ⇒ 语义是
 * "**可点 ⇒ handler 必过**"，两处不会各说各话。handler 里的判断**保留**（双保险：
 * 程序化触发、或将来有人把按钮换成别的形态时不至于裸奔）。</p>
 */
/** 删除确认框输入的是工作区名：走 `workspaceForm.name`（必填 + ≤120 码点 + 禁控制字符）。 */
const tried = ref(false);
const deleteNameValidation = computed(() =>
    validateField("workspaceForm.name", deleteConfirmName.value, { touched: tried.value }),
);

const deleteNameConfirmed = computed(() => {
    const expected = auth.workspace?.name?.trim() ?? "";
    const entered = deleteConfirmName.value.trim();
    return entered.length > 0 && (entered === expected || entered === workspaceDisplayLabel.value);
});

async function handleDelete() {
    const ws = auth.workspace;
    tried.value = true;
    if (!ws || deleting.value || deleteNameValidation.value.submitDisabled) return;
    if (!deleteNameConfirmed.value) {
        deleteError.value = t("workspace.settingsDeleteNameMismatch");
        return;
    }
    deleting.value = true;
    deleteError.value = "";
    const deletedLabel = workspaceDisplayLabel.value;
    try {
        await api.deleteWorkspace(ws.id);
        auth.workspace = null;
        clearTabWorkspace();
        confirmDeleteOpen.value = false;
        toast.success(t("workspace.settingsDeleted", { name: deletedLabel }));
        sessionStore.resetForUserSwitch();
        await router.replace({ name: "workbench-home" });
    } catch (cause) {
        const message =
            cause instanceof ApiError ? cause.message : t("workspace.settingsDeleteFailed");
        logger.error("Delete workspace failed", cause);
        deleteError.value = message;
        toast.error(message);
    } finally {
        deleting.value = false;
    }
}

/**
 * **先取工作区，再初始化编辑态** —— 顺序是承重的，不是风格问题。
 *
 * <p>`startEdit()` 不等加载就会把 `editDescription` 初始化为 `auth.workspace?.description ?? ""`，
 * 而此刻 store 里的 workspace 可能只有 `{ id }`（深链或刷新）。
 * ⇒ 输入框停在空串，且 `startEdit` 之后没有任何 watch 重新初始化。`handleSave()` 又**无条件**发送
 * `description`（`name` 有 `|| undefined` 兜底，`description` 没有）⇒ 只改名字点保存就把既有描述清空。</p>
 *
 * <p>为什么不是「保存时判断值有没有变」：那是给症状打补丁 —— 初值错的地方还留着，下一个读
 * `editName`/`editDescription` 的字段（或在别处复用 `startEdit`）会再踩一次。顺序修正只有一处。</p>
 */
onMounted(async () => {
    // 本页的编辑入口与只读态都看 `canManageWorkspace`（auth.ts:261-265），它的**权威来源**
    // 是 `/me/permissions` 投影；页面必须自己确保投影被加载，否则 `user.capabilities` 缺失或
    // 过期的会话（深链、缓存）在这里恒只读。
    // **void 而不 await**：不挡住工作区数据加载；该 promise 内部 try/catch 从不 reject（auth.ts:161-178）；
    // 单飞（auth.ts:182-185）保证与配置面板共用同一次请求。
    void auth.ensureSelfPermissions();
    await loadWorkspace();
    startEdit();
});
</script>

<template>
    <section
        class="min-h-full min-w-0 max-w-full max-md:overflow-x-hidden"
        data-testid="workspace-settings-page"
    >
        <!-- 工作区设置不是「设置区的一层」（全局设置只有实例/用户两层），
             所以不复用 SettingsLayerHeader 的「设置 › 工作区层」面包屑，页面自带标题头。
             工作区配置在本页用 tab（`?tab=config`），没有域段路由。 -->
        <header
            data-testid="workspace-settings-header"
            class="sticky top-0 z-10 border-b bg-background/95 backdrop-blur"
        >
            <div
                class="mx-auto flex w-full max-w-6xl flex-wrap items-start justify-between gap-3 px-6 pt-4 pb-3"
            >
                <div class="min-w-0">
                    <h1
                        data-testid="workspace-settings-title"
                        class="text-2xl leading-tight font-semibold tracking-tight"
                    >
                        {{ t("workspace.settingsTitle") }}
                    </h1>
                    <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                        {{ t("workspace.settingsDesc") }}
                    </p>
                </div>
                <!--
                    工具行动作**放进页头**，与标题同一行流式排布。
                    若单独占内容区第一行、紧贴页签条，深色主按钮看起来像压在页签上的浮层；
                    放进 sticky 页头后它随页头一起滚动，页签在内容区独立成行，
                    任何视口下都不会覆盖页签命中区。
                -->
                <div class="flex flex-wrap items-center gap-2" data-testid="ws-settings-actions">
                    <Button
                        variant="ghost"
                        size="sm"
                        data-testid="ws-settings-back"
                        @click="goBackToWorkspace"
                    >
                        {{ t("workspace.settingsBack") }}
                    </Button>
                </div>
            </div>
        </header>
        <div class="min-w-0 max-w-full">
            <div
                class="mx-auto w-full min-w-0 max-w-6xl px-6 py-6"
                data-testid="ws-settings-content"
            >
                <div
                    v-if="loadError"
                    class="mb-3 flex flex-wrap items-center gap-2 px-3 py-2 text-sm bg-red-100 text-red-800 rounded"
                    data-testid="workspace-settings-error"
                >
                    <span>{{ t("common.error") }}: {{ loadError }}</span>
                    <Button
                        variant="outline"
                        size="sm"
                        data-testid="ws-settings-retry"
                        :disabled="loading"
                        @click="() => void retryLoad()"
                    >
                        <LoaderCircle v-if="loading" class="mr-1 inline-block size-3" />
                        {{ t("workspace.settingsRetry") }}
                    </Button>
                </div>

                <template v-else>
                    <!--
                        用 vendor `Tabs`，不手写 div+button：手写版四个 tab 的 `role` /
                        `aria-selected` / `aria-current` / `tabindex` 全为 null，祖先链也没有
                        `nav` / `tablist` / `aria-label` ⇒ 屏幕阅读器读到四个**无状态的按钮**，
                        不知道当前在哪个 tab；选中态只剩 `border-b-2` 的颜色。

                        为什么用 vendor：同包 `WorkspaceMembersView.vue` 已是正确样板。vendor 自带
                        `role=tablist`（`TabsList`）、`role=tab` + `aria-selected` + `aria-controls`
                        + roving tabindex + **方向键切换**；手搓补 `aria-selected` 只是补了一半，
                        还会丢掉键盘语义 —— 补一半的无障碍比完全没有更危险（会让人以为已合规）。

                        `aria-label` 必须落在 `role=tablist` 的那个元素上（即 `TabsList`）：
                        放在 `Tabs` 根上会挂到无 role 的外层 div，`tablist` 自身名字仍为空 ⇒ 关联不上。
                        `data-testid` 原样保留（既有 spec 依赖 `ws-settings-tab-*`）。
                    -->
                    <WorkspaceSettingsTabs
                        :model-value="activeTab"
                        :tabs="tabs"
                        :tabs-label="t('workspace.settingsTabsLabel')"
                        @update:model-value="(value) => switchTab(value as SettingsTab)"
                    />

                    <!--
                        ?tab=credentials|knowledge 由 `tabFromQuery` 静默回落「常规」——不渲染指路条。
                    -->

                    <WorkspaceConfigPanel v-if="activeTab === 'config'" />

                    <!--
                        MCP 与技能面板的**权限门必须跟着组件走**：`McpResourceView` 搬出 /settings 时
                        曾漏掉 `:readonly="!auth.canWriteWorkspace"`，VIEWER 在资源页看到可编辑 JSON 框。
                        技能面板没有写面（只读呈现 + 明写「写操作未开放」），故无 readOnly prop 可传。
                    -->
                    <div v-if="activeTab === 'mcp'" data-testid="ws-settings-mcp">
                        <WorkspaceMcpPanel
                            :workspace-id="workspaceId"
                            :readonly="!auth.canWriteWorkspace"
                            :can-manage="canManageWorkspaceMcp"
                        />
                    </div>

                    <div v-if="activeTab === 'skills'" data-testid="ws-settings-skills">
                        <WorkspaceSkillsPanel :workspace-id="workspaceId" />
                    </div>

                    <div v-if="activeTab === 'audit'" data-testid="ws-settings-audit">
                        <WorkspaceGovernanceLogPanel :workspace-id="workspaceId" />
                    </div>

                    <div v-if="activeTab === 'general'" data-testid="ws-settings-general">
                        <div class="border rounded-lg mb-2 overflow-hidden">
                            <div class="px-4 py-3 text-sm font-medium bg-muted/30">
                                {{ t("workspace.settingsGeneralTitle") }}
                            </div>
                            <p
                                v-if="isSeededDefaultWorkspace"
                                class="px-4 py-2 text-xs text-muted-foreground"
                                data-testid="ws-settings-host-path-hint"
                            >
                                {{ t("workspace.userDataDirectoryHint") }}
                            </p>

                            <div
                                v-if="auth.canManageWorkspace"
                                class="px-4 py-3 space-y-3 text-sm"
                                data-testid="ws-settings-edit"
                            >
                                <div class="grid gap-2">
                                    <label class="text-sm font-medium" for="ws-settings-name-input">
                                        {{ t("workspace.settingsName") }}
                                    </label>
                                    <Input
                                        id="ws-settings-name-input"
                                        v-model="editName"
                                        maxlength="120"
                                        data-testid="ws-settings-name-input"
                                    />
                                </div>
                                <div class="grid gap-2">
                                    <label
                                        class="text-sm font-medium"
                                        for="ws-settings-description-input"
                                    >
                                        {{ t("workspace.settingsDescription") }}
                                    </label>
                                    <Input
                                        id="ws-settings-description-input"
                                        v-model="editDescription"
                                        maxlength="500"
                                        data-testid="ws-settings-description-input"
                                    />
                                </div>
                                <div class="grid gap-2 sm:grid-cols-2">
                                    <template v-if="disclosedHostPath">
                                        <span class="text-muted-foreground">{{
                                            t("workspace.settingsHostPath")
                                        }}</span>
                                        <span
                                            data-testid="ws-settings-host-path"
                                            class="min-w-0 font-mono text-xs break-all select-all"
                                        >
                                            {{ disclosedHostPath }}
                                        </span>
                                    </template>
                                    <span class="text-muted-foreground">{{
                                        t("workspace.settingsExecutionMode")
                                    }}</span>
                                    <span class="flex min-w-0 flex-wrap items-center gap-2">
                                        <span data-testid="ws-settings-execution-mode">{{
                                            executionModeLabel
                                        }}</span>
                                        <!--
                                            WCAG 2.2 SC 2.5.8（24×24 AA）：实测 48×**19.2** ——
                                            `text-xs` 行盒（12 × 1.6）。`<a>` 是 inline ⇒ min-height
                                            对它不生效，必须 `inline-flex items-center` 才顶得起盒；
                                            补 `min-h-7`（4px × 7 = 28px）只动命中盒，字号/下划线不动。
                                        -->
                                        <RouterLink
                                            class="inline-flex min-h-7 items-center text-xs text-primary underline"
                                            :to="{
                                                name: 'workspace-environment',
                                                params: { workspaceId },
                                            }"
                                            data-testid="ws-settings-go-environment"
                                        >
                                            {{ t("workspace.settingsGoEnvironment") }}
                                        </RouterLink>
                                    </span>
                                </div>
                                <!-- 后端标识收进「技术详情」（组件见 WorkspaceTechnicalDetails.vue；
                                     可编辑/只读两态共用）。 -->
                                <WorkspaceTechnicalDetails
                                    :workspace-id="workspaceId"
                                    :execution-mode="auth.workspace?.executionMode"
                                />
                                <p v-if="editError" class="text-sm text-destructive">
                                    {{ editError }}
                                </p>
                                <div class="flex flex-wrap gap-2">
                                    <Button
                                        :disabled="saving"
                                        data-testid="ws-settings-save"
                                        @click="() => void handleSave()"
                                    >
                                        <LoaderCircle
                                            v-if="saving"
                                            class="mr-1 inline-block size-3"
                                        />
                                        {{ saving ? t("common.saving") : t("common.save") }}
                                    </Button>
                                    <!--
                                        「红只在确认时出现」：这里是入口按钮，不可恢复的删除在
                                        workspace-delete-confirm 弹窗的 ws-delete-confirm-btn（destructive）
                                        —— 红只该在那里。行内入口保持中性，可发现性靠位置固定（页面底部危险区）
                                        + 文字标签「删除工作区」+ 弹窗内的名称输入门。
                                    -->
                                    <Button
                                        variant="outline"
                                        data-testid="ws-settings-delete"
                                        @click="confirmDeleteOpen = true"
                                    >
                                        {{ t("workspace.settingsDeleteTitle") }}
                                    </Button>
                                </div>
                            </div>

                            <div v-else class="px-4 py-3 space-y-2 text-sm">
                                <div class="flex justify-between gap-3">
                                    <span class="text-muted-foreground">{{
                                        t("workspace.settingsName")
                                    }}</span>
                                    <span data-testid="ws-settings-name">{{
                                        workspaceDisplayLabel || "—"
                                    }}</span>
                                </div>
                                <div class="flex justify-between gap-3">
                                    <span class="text-muted-foreground">{{
                                        t("workspace.settingsDescription")
                                    }}</span>
                                    <span class="min-w-0 break-words">{{
                                        workspaceDisplayDescriptionText || "—"
                                    }}</span>
                                </div>
                                <div class="flex justify-between gap-3">
                                    <span class="text-muted-foreground">{{
                                        t("workspace.settingsExecutionMode")
                                    }}</span>
                                    <span data-testid="ws-settings-execution-mode">{{
                                        executionModeLabel
                                    }}</span>
                                </div>
                                <div v-if="disclosedHostPath" class="flex justify-between gap-3">
                                    <span class="text-muted-foreground">{{
                                        t("workspace.settingsHostPath")
                                    }}</span>
                                    <span
                                        data-testid="ws-settings-host-path"
                                        class="min-w-0 font-mono text-xs break-all select-all"
                                    >
                                        {{ disclosedHostPath }}
                                    </span>
                                </div>
                                <WorkspaceTechnicalDetails
                                    :workspace-id="workspaceId"
                                    :execution-mode="auth.workspace?.executionMode"
                                />
                            </div>
                        </div>
                    </div>
                </template>
            </div>
        </div>

        <AlertDialog :open="confirmDeleteOpen" @update:open="(v) => (confirmDeleteOpen = v)">
            <AlertDialogContent data-testid="workspace-delete-confirm" aria-modal="true">
                <AlertDialogHeader>
                    <AlertDialogTitle class="text-destructive">
                        {{ t("workspace.settingsDeleteConfirmTitle") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{
                            t("workspace.settingsDeleteConfirmDesc", {
                                name: workspaceDisplayLabel,
                            })
                        }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <div
                    class="rounded-md border border-blue-200 bg-blue-50 px-3 py-2 text-xs leading-6 text-blue-900 dark:border-blue-900 dark:bg-blue-950 dark:text-blue-100"
                >
                    · {{ t("workspace.settingsDeleteImpactRuntime") }}<br />
                    · {{ t("workspace.settingsDeleteImpactStorage") }}<br />
                    · {{ t("workspace.settingsDeleteImpactSessions") }}
                </div>
                <div class="grid gap-2">
                    <label
                        id="ws-delete-confirm-label"
                        class="text-sm font-medium"
                        for="ws-delete-confirm-input"
                    >
                        {{ t("workspace.settingsDeleteInputLabel") }}
                    </label>
                    <Input
                        id="ws-delete-confirm-input"
                        aria-labelledby="ws-delete-confirm-label"
                        v-model="deleteConfirmName"
                        data-form-field="workspaceForm.name"
                        :placeholder="workspaceDisplayLabel"
                        data-testid="ws-delete-confirm-input"
                    />
                    <p
                        v-if="deleteNameValidation.showError"
                        class="text-sm text-destructive"
                        data-testid="ws-delete-confirm-shared-error"
                    >
                        {{ t(deleteNameValidation.primaryIssue!.messageKey) }}
                    </p>
                    <p v-if="deleteError" class="text-sm text-destructive">{{ deleteError }}</p>
                </div>
                <AlertDialogFooter>
                    <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                    <Button
                        variant="destructive"
                        :disabled="
                            deleting || !deleteNameConfirmed || deleteNameValidation.submitDisabled
                        "
                        data-testid="ws-delete-confirm-btn"
                        @click="() => void handleDelete()"
                    >
                        <LoaderCircle v-if="deleting" class="mr-1 inline-block size-3" />
                        {{ t("workspace.settingsDeleteConfirmBtn") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>
