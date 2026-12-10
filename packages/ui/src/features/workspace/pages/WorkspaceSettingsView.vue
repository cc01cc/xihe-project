<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { useAuthStore } from "../../../stores/auth";
import { useSessionStore } from "../../../stores/session";
import { api, ApiError } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { clearTabWorkspace, writeTabWorkspace } from "../../../lib/workspaceContext";
import { workspacePath } from "../../../lib/routes";
import { workspaceDisplayDescription, workspaceDisplayName } from "../../../lib/workspaceName";
import {
    discloseHostPath as discloseHostPathFor,
    type HostPathPrincipal,
} from "../lib/hostPathDisclosure";
import WorkspaceConfigPanel from "../components/WorkspaceConfigPanel.vue";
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

// PLAN-0560：每工作区设置页（常规/成员）。
// PLAN-0565：「成员」tab（裁定 #2——EDITOR 只读可见、VIEWER 不渲染）。
//
// task-253（用户 2026-11-10 裁定）：曾**移除「配置」tab 与域段路由**
// （/workspace/:id/settings/:domain），因为**全局** config 的 workspace 层在 UI 侧失效。
// **该状态已被 PLAN-0773 M4-1 / task-190 取代（Lead 2026-11-13 裁定形态 B2，提交 d0864b59e）**：
// 配置 tab 按**按工作区**的层接回同一 URL 树（`?tab=config`，见下方 tabs 与模板），
// 同批 `lib/settingsIa.ts` 收窄为 `Exclude<ConfigLayer, "workspace">` ⇒ **全局设置仍三层**，
// task-253 的退役事实在全局面继续成立。两者不是同一层，别把本段读成「配置 tab 是残留」。
// （task-468 / D-1330：本段旧表述与下方 tabs 并存曾误导排查，把过期 e2e 断言当成产品缺陷。）
// 写面只走 task-1863 的 `/workspaces/{workspaceId}/config/{domain}`；旧全局 workspace 写路由已删除。
//
// **D-1432 / task-41（用户 2026-11-15 裁定）：MCP 与技能的「本工作区」层搬回本页**（反向 D-1023）。
// 只搬这两项、只搬 WORKSPACE 层：`credentials` / `knowledge` **仍留在资源区**（用户没点它们），
// 实例层 / 个人层也在资源区不动。资源区对应层改为**指路**（`WorkspaceLayerMovedNotice`，
// 语义沿用 D-1023：不 404、不静默跳走）。旧的 `?tab=mcp` 从「回落常规 + 迁移提示」**变成真页签**。
//
// D-1019 / task-209（用户 2026-11-12 裁定「一次性改完、不留旧兼容」）：**再撤掉 `mcp` /
// `credentials` / `knowledge` 三个 tab**。它们与 `/resources/{mcp,credentials}?layer=WORKSPACE`
// 渲染的是**同一个组件**（`WorkspaceMcpPanel` / `CredentialsPanel ownerType=WORKSPACE`，
// 见 PLAN-0772 M2 的资源区搬家）⇒ 留着就是两份入口，且文案与权限各自漂移。
//
// task-145 / DSD-1511（2026-11-20 用户：MVP 前不留「请到别处」的空壳）：原 D-1019 的
// 「回落到「常规」并就地告知迁移地址」提示条**已整块删除**，旧 ?tab= 现在静默回落「常规」
// —— 迁移公告是临时产物，用户裁定不留。下面这条注释保留原委，说明为什么不再有提示条。
//
// 旧 `?tab=` 的处置（task-145 之前的口径，仅存档）：**回落到「常规」并就地告知迁移地址**（不是 404）。理由：①与 task-253
// 的 `?tab=config` 同口径，那条回落行为已被 `e2e/mock/config-settings.spec.ts:194-195` 与
// `e2e/real/approval-policy.spec.ts:128` 当作既有契约在用；②旧链接来自书签/文档/外部引用，
// 回落到一个能解释「东西搬到哪了」的页面比 404 更有用（404 只能让人以为页面坏了）。
// task-236（M4-3）：「成员」已提升为一级页 /workspace/:id/members —— 本页只剩
// 配置 / 常规两个 tab；旧 ?tab=members 深链**重定向**到新页（见下方 watch），不回落不 404。
type SettingsTab = "config" | "mcp" | "skills" | "general";

const route = useRoute(),
    router = useRouter(),
    auth = useAuthStore(),
    sessionStore = useSessionStore(),
    { t } = useI18n();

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
 * task-1505 的真栈权限门：`mcp-settings` 只认 `workspace:admin`（WS_OWNER 含它），
 * **实例管理员不自动放行**。不能用 `auth.canManageWorkspace` —— 它把 `isAdmin` 也算进来；
 * 这里读 `/me/capabilities.workspaceAdminOf` 的显式列表，与 CP `AuthzContext.canWorkspaceAdmin`
 * 同一来源（实例绑定的 workspace:admin 会展开为成员工作区，裸 instance:admin 不会）。
 */
const canManageWorkspaceMcp = computed(() =>
    auth.capabilities.workspaceAdminOf.includes(workspaceId.value),
);

/**
 * task-1133 要求 1（A-06/F26）：执行后端原来直显原始值（`windows-mxc` / `direct_attach`）。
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
 * task-51 / batch-02（P1）：本页「物理目录」行原先把 `storageRef`（= 工作区 UUID，
 * 见 `WorkspaceService:529`）当成物理目录显示 —— 用户在设置页看到 `e005df0b-…`，
 * 环境页同一个工作区却写着 `h:/zeotmp/task-7/ws`（两张截图见
 * `.tmp/xh/b02-tab-设置.png` / `b02-tab-环境.png`）。
 *
 * <p>真因是**绑错字段**而不是后端缺字段：`GET /workspaces/{id}` 早已返回 `hostPath`
 * （`WorkspaceController#toMap`，仅 owner/admin 给值，其余人 null），前端也解析进了
 * `ApiWorkspace.hostPath`（`normalizeWorkspace`）。所以这里改读 `hostPath`，
 * **且必须与「环境」页同一套披露规则**（`lib/hostPathDisclosure`）—— 否则就是把
 * 环境页刻意对普通成员隐藏的宿主机路径从这里漏出去。</p>
 *
 * <p>`auth.workspace` 的缓存形态（sessionStorage `xihe-workspace`）只有 id/name/role，
 * 不带 `hostPath`；本页 `loadWorkspace()` 会 await `auth.selectWorkspace()` 真实拉一次
 * 工作区，所以 `hostPath` 在本页是可靠的。拿不到（null 安全投影 / 无权限）⇒ 整行不渲染，
 * **绝不留 `—` 让人以为是"路径暂时为空"**，更不在前端拼路径。</p>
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
    if (q === "config" || q === "mcp" || q === "skills") return q;
    return "general";
}
const activeTab = ref<SettingsTab>(tabFromQuery(route.query.tab));

// 外部 query 变化要能回到页面状态（深链、浏览器前进/后退、别人贴过来的链接）。
watch(
    () => route.query.tab,
    (q) => {
        // task-236（M4-3）：成员是**一级页**了 —— 旧 ?tab=members 深链直接 replace 过去
        // （单入口：设置页不再留成员 tab；内容同一组件，PLAN-0626 深链契约 = 链接仍可用）。
        if (q === "members") {
            if (workspaceId.value) {
                void router.replace({
                    name: "workspace-members",
                    params: { workspaceId: workspaceId.value },
                });
            }
            return;
        }
        // task-145 / DSD-1511：旧的 ?tab=credentials|knowledge 不再有指路条，`tabFromQuery`
        // 对它们返回 "general" ⇒ 静默回落，URL 保留原 query（不跳转、不报错）。
        const next = tabFromQuery(q);
        if (next !== activeTab.value) activeTab.value = next;
    },
    { immediate: true },
);

// task-253：域段模式（/workspace/:id/settings/:domain）随工作区配置层一起移除 ——
// 该模式下唯一的域内页签「工具分类」也就没有宿主了（G9/task-153 的工作区入口在本轮消失，
// 已作为「产品面减少」报 Lead 裁定；ToolFacesView 本身与实例层入口不受影响）。
const tabs = computed<{ key: SettingsTab; label: string }[]>(() => {
    const base: { key: SettingsTab; label: string }[] = [
        // PLAN-0773 M4-1（task-190）：配置 tab 回来了 —— 但这次是**按工作区**的层
        // （`ConfigLayer` 新增 `workspace`），不是 task-253 退役的那层废弃全局入口。
        // 域清单不在这里：面板只渲染 `layer="workspace"`，域集由 `LAYER_DOMAINS` 交给它。
        { key: "config", label: t("workspace.settingsTabConfig") },
        // D-1432 / task-41：MCP 与技能的「本工作区」层搬回本页（只这两项、只这一层）。
        // 它们不按角色过滤：MCP 的写面由面板的 `readonly` 门守（与搬家前资源页同一门），
        // 技能面板本身没有写面 —— 两处都不是「藏起来」而是「看得见但改不了」。
        { key: "mcp", label: t("workspace.settingsTabMcp") },
        { key: "skills", label: t("workspace.settingsTabSkills") },
        { key: "general", label: t("workspace.settingsTabGeneral") },
    ];
    return base;
});

// task-236（M4-3）：成员 tab 已撤（提升为一级页）—— VIEWER 深链 ?tab=members 由上方
// watch 直接重定向到成员页；成员页自己按 canViewMembers 三态决定是否渲染面板
// （BL-344 语义移入 WorkspaceMembersView.vue，本页不再承载）。

const loadError = ref(""),
    loading = ref(false);

function switchTab(tab: SettingsTab) {
    if (activeTab.value === tab) return;
    activeTab.value = tab;
    // PLAN-0772 M2（design.md 决策 9）：页签切换**写回 URL**。改前全仓 6 处读 `?tab=`、只有 2 处写，
    // 本组件一个都不写 ⇒ 「切到 MCP 后复制链接」打开的是常规页（典型的"看着像有深链其实没有"）。
    // `general` 是默认页签，落 URL 时省略它（否则同一页有两个地址）。
    const { tab: _ignored, ...rest } = route.query;
    void router.push({ query: tab === "general" ? rest : { ...rest, tab } });
}

// T3.7 头部动作组：新建对话复用 ?newChat=1 语义（Sidebar.startNewChat 同口径）。
function newChat() {
    if (!workspaceId.value) return;
    void router.push({ path: workspacePath(workspaceId.value), query: { newChat: "1" } });
}

function goEnvironment() {
    if (!workspaceId.value) return;
    void router.push({
        name: "workspace-environment",
        params: { workspaceId: workspaceId.value },
    });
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
        // task-51：`selectWorkspace` 命中逐 tab 缓存时会**短路**（auth.ts:578-583），而缓存对象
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

// T2.6 常规编辑（OWNER）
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

// T2.6 删除（OWNER）：逻辑删除 + 名称确认，成功后回 workbench-home。
const confirmDeleteOpen = ref(false),
    deleteConfirmName = ref(""),
    deleting = ref(false),
    deleteError = ref("");

/**
 * task-32（ui-2 自审 batch-1 D1）：destructive 确认按钮的 `disabled` 必须**由输入派生**，
 * 不能只在 `handleDelete()` 里拦。改前实测（`readings/verify4.json deleteGuard`）：
 * `confirmDisabled=false` ⇒ 空名也能点，点下去才由 handler 报「请输入完整的工作区名称以确认删除」
 * —— 键盘/读屏用户拿不到"还不能点"的先行信号（`disabled` 是 AT 与键盘都能读到的状态），
 * 指针用户则多一次无效点击。
 *
 * <p>判据与 handler **同一条**（`trim()` 后逐字相等）+ 额外要求工作区名非空 ⇒ 语义是
 * "**可点 ⇒ handler 必过**"，两处不会各说各话。handler 里的判断**保留**（双保险：
 * 程序化触发、或将来有人把按钮换成别的形态时不至于裸奔）。</p>
 */
const deleteNameConfirmed = computed(() => {
    const expected = auth.workspace?.name?.trim() ?? "";
    const entered = deleteConfirmName.value.trim();
    return entered.length > 0 && (entered === expected || entered === workspaceDisplayLabel.value);
});

async function handleDelete() {
    const ws = auth.workspace;
    if (!ws || deleting.value) return;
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
 * task-341 ①：**先取工作区，再初始化编辑态** —— 顺序是承重的，不是风格问题。
 *
 * <p>旧写法 `onMounted(() => { startEdit(); void loadWorkspace(); })` 让 `startEdit()` 先跑且不等加载：
 * `editDescription` 的初值取 `auth.workspace?.description ?? ""`（`:206-210`），而此刻 store 里的
 * workspace 可能只有 `{ id }`（深链/刷新、或 `migrateLegacyWorkspace` 迁出来的 `{ id, name }`）
 * ⇒ 输入框停在空串，且`startEdit` 之后没有任何 watch 重新初始化。`handleSave()` 又**无条件**发送
 * `description`（`name` 有 `|| undefined` 兜底，`description` 没有）⇒ 只改名字点保存就把既有描述清空。
 * 实测读数见 `e2e/mock/task63-wire-field-behavior.spec.ts` 与 `task-63`。</p>
 *
 * <p>为什么不是「保存时判断值有没有变」：那是给症状打补丁 —— 初值错的地方还留着，下一个读
 * `editName`/`editDescription` 的字段（或在别处复用 `startEdit`）会再踩一次。顺序修正只有一处。</p>
 */
onMounted(async () => {
    // task-472（D-1367，健壮性/潜在缺陷）：本页的编辑入口与只读态都看 `canManageWorkspace`
    // （auth.ts:261-265），它的**权威来源**是 `/me/permissions` 投影；页面必须自己确保投影被加载，
    // 否则 `user.capabilities` 缺失或过期的主体（cached pre-upgrade / 深链）在这里恒只读。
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
        <!-- task-253：工作区设置不再是「设置区的一层」（全局设置只有实例/用户两层），
             所以不再复用 SettingsLayerHeader 的「设置 › 工作区层」面包屑，页面自带标题头。
             工作区配置 tab 与域段路由同时移除 —— 那块面走的是已废弃的 /config/workspace/**。 -->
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
                    task-1132 / A-03：工具行动作**放进页头**，与标题同一行流式排布。
                    改前它单独占内容区第一行、紧贴页签条，深色主按钮看起来像压在页签上的浮层
                    （A 段截图 05-workspace-settings.png）；放进 sticky 页头后它随页头一起滚动，
                    页签在内容区独立成行，任何视口下都不会覆盖页签命中区。
                -->
                <div class="flex flex-wrap items-center gap-2" data-testid="ws-settings-actions">
                    <Button size="sm" data-testid="ws-settings-new-chat" @click="newChat">
                        {{ t("sidebar.newChat") }}
                    </Button>
                    <Button
                        variant="outline"
                        size="sm"
                        data-testid="ws-settings-environment"
                        @click="goEnvironment"
                    >
                        {{ t("workspace.settingsGoEnvironment") }}
                    </Button>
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
                        task-81 P1-2（与 task-53 item 8 同一件事）：改用 vendor `Tabs`，不再手写 div+button。

                        改前实测（`/workspace/<id>/settings`）：四个 tab 的 `role` / `aria-selected` /
                        `aria-current` / `tabindex` **全为 null**，向上四层祖先链无 `nav` / `tablist` /
                        `aria-label` ⇒ 屏幕阅读器读到四个**无状态的按钮**，不知道当前在哪个 tab；
                        选中态只由 `border-b-2` 的颜色表达（纯视觉）。

                        为什么用 vendor 而不是手搓 `<nav>`：同包 `WorkspaceMembersView.vue:71` 已是正确
                        样板。vendor 自带 `role=tablist`（`TabsList`）、`role=tab` + `aria-selected`
                        + `aria-controls` + roving tabindex + **方向键切换**；手搓补 `aria-selected`
                        只是补了一半，还会丢掉键盘语义 —— 补一半的无障碍比完全没有更危险（会让人
                        以为已合规）。

                        `aria-label` 必须落在 `role=tablist` 的那个元素上（即 `TabsList`）：实测放在
                        `Tabs` 根上会挂到无 role 的外层 div，`tablist` 自身名字仍为空 ⇒ 关联不上。
                        `data-testid` 原样保留（`config-settings.spec.ts` / `WorkspaceSettingsView.spec.ts`
                        依赖 `ws-settings-tab-*`）。
                    -->
                    <WorkspaceSettingsTabs
                        :model-value="activeTab"
                        :tabs="tabs"
                        :tabs-label="t('workspace.settingsTabsLabel')"
                        @update:model-value="(value) => switchTab(value as SettingsTab)"
                    />

                    <!--
                        task-145 / DSD-1511：原 D-1019 的「已迁到资源区」指路条整块删除。
                        旧 ?tab=credentials|knowledge 现在由 `tabFromQuery` 静默回落「常规」。
                    -->

                    <WorkspaceConfigPanel v-if="activeTab === 'config'" />

                    <!--
                        D-1432 / task-41：搬回来的两个面板。**权限门必须跟着搬** ——
                        `task-209` 记过一次真事故：`McpResourceView` 搬出 /settings 时漏了
                        `:readonly="!auth.canWriteWorkspace"`，VIEWER 在资源页看到可编辑 JSON 框。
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
                                            task-60（SC 2.5.8 24×24 AA）：实测 48×**19.2** ——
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
                                <!-- task-1133 要求 1：后端标识收进「技术详情」（组件见
                                     WorkspaceTechnicalDetails.vue；可编辑/只读两态共用）。 -->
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
                                        task-85（DEV-011 §10:153「红，只在确认时出现」）：这里是入口按钮，
                                        不可恢复的删除在 workspace-delete-confirm 弹窗的 ws-delete-confirm-btn（:726
                                        destructive）—— 红只该在那里。行内入口中性后仍靠位置固定（页面底部危险区）
                                        + 文字标签「删除工作区」+ 弹窗内的名称输入门保持可发现性（:168-169）。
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
                        :placeholder="workspaceDisplayLabel"
                        data-testid="ws-delete-confirm-input"
                    />
                    <p v-if="deleteError" class="text-sm text-destructive">{{ deleteError }}</p>
                </div>
                <AlertDialogFooter>
                    <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                    <Button
                        variant="destructive"
                        :disabled="deleting || !deleteNameConfirmed"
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
