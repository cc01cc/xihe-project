<script setup lang="ts">
/**
 * PLAN-0608 (T1.5 / review P0-2): the explicit workspace picker.
 *
 * Before this view the UI had no way to express "open THIS workspace": login
 * wrote the fallback into the tab context and every request followed it, while
 * a 409 had nowhere to go but a toast. The picker makes "not chosen yet" a real
 * state and gives the user a working path to any workspace they belong to.
 *
 * task-38（用户 2026-11-20 11:32 裁定）：`/workbench` 从「选择工作区」升级成**工作台详情页** ——
 * 原文「这个页面也能选择已有的工作区之类的，就是一个工作台的详情页，然后能做一些简单的操作或者
 * 跳转索引」。所以本页现在四个面：① 页头 + 主操作（新建会话 / 新建工作区）；② 已有工作区
 * （列表 / 搜索 / 空态，既有 testid 全部保留）；③ 最近的独立会话（实数据索引）；④ 全局跳转
 * （成员 / 资源 / 设置）。
 *
 * <p><b>「最近的独立会话」取不到就整块不渲染</b>：它是索引、不是主路径。用一个错误条把「其实
 * 能建会话」的页面变成故障现场，比少一个块更糟；失败只留 `logger.warn` 的 cause。</p>
 *
 * <p><b>全局跳转为什么是 `<a href>` + `@click.prevent` 而不是 RouterLink</b>：`href` 是这一行的
 * 事实（可右键新开、可复制、e2e 直接断言），跳转仍走 `router.push` 保持 SPA 语义；顺带让本页的
 * 单测不依赖 vue-router 的组件注册（那份 spec 把 vue-router 整块替身掉了）。</p>
 */
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { api, type ApiWorkspace, type SessionResponse } from "../composables/api";
import { standaloneChatPath, workspacePath } from "../lib/routes";
import { isExplicitPickerEntry } from "../lib/lastLocation";
import { shortId } from "../lib/shortId";
import { clearTabWorkspace, readTabWorkspaceId, writeTabWorkspace } from "../lib/workspaceContext";
import { logger } from "../lib/logger";
import { presentCauseError } from "../lib/errorMessages";
import {
    Boxes,
    CalendarDays,
    FolderPlus,
    Inbox,
    ListChecks,
    MessageSquarePlus,
    Settings,
    Users,
} from "@lucide/vue";
import { Empty, EmptyContent, EmptyHeader, EmptyMedia, EmptyTitle } from "./ui/empty";
import WorkspaceCreateDialog from "../features/workspace/components/WorkspaceCreateDialog.vue";
import StandaloneSessionDialog from "./sidebar/StandaloneSessionDialog.vue";
import { CALENDAR_PATH, NOTIFICATIONS_PATH, SCHEDULED_TASKS_PATH } from "../lib/globalModules";

const { t } = useI18n();
const router = useRouter();
const route = useRoute();

/**
 * PLAN-0614 T2.1: 空态直接给"创建你的第一个工作区"入口（复用既有对话框，不新增页面/路由）。
 *
 * 声明位置压在下面的 `?create=1` watcher **之前**：那条 watcher 是 `immediate: true`，
 * 回调在 setup 期间就跑，若 ref 还在后面声明就是 TDZ —— 带 `?create=1` 进来会
 * `ReferenceError: Cannot access 'createOpen' before initialization`，选择面整体挂不起来。
 * 这个顺序 bug 在拆左栏路由跳转时被子测抓出来（task-147），不是新引入的。
 */
const createOpen = ref(false);

/**
 * D-1220 ②（task-365 B）：左栏「工作区」区头的 `+` 用 `?create=1` 唤起创建对话框 ——
 * 左栏是全局 chrome、不持有本页状态，query 是它和页之间唯一的耦合面，
 * 顺带让「新建工作区」变成可分享深链。消费后立刻抹掉参数（与 `?newChat=1` 同形）。
 */
watch(
    () => route.query.create,
    (request) => {
        if (request !== "1") return;
        createOpen.value = true;
        void router.replace({ query: { ...route.query, create: undefined } });
    },
    { immediate: true },
);

/**
 * task-537：从守卫回来时带着 `?invalidWorkspace=1` —— 说明用户手里那条链接里的工作区 id
 * 不是 UUID（旧书签、手改地址、复制粘贴残缺）。这里必须**明说**「链接无效」并给出下一步，
 * 不能让用户对着一份正常的列表猜自己刚才做错了什么。只消费一次，抹掉参数。
 */
const invalidWorkspaceLink = ref(route.query.invalidWorkspace === "1");
watch(
    () => route.query.invalidWorkspace,
    (flag) => {
        if (flag !== "1") return;
        invalidWorkspaceLink.value = true;
        void router.replace({ query: { ...route.query, invalidWorkspace: undefined } });
    },
    { immediate: true },
);

const workspaces = ref<ApiWorkspace[]>([]);
const loading = ref(true);
const error = ref<string | null>(null);
const selecting = ref<string | null>(null);
/** task-169 / F-02：列表页三件套 —— 新建入口（header）+ 搜索过滤 + 空态出口。 */
const query = ref("");
const filteredWorkspaces = computed(() => {
    const q = query.value.trim().toLowerCase();
    if (!q) return workspaces.value;
    return workspaces.value.filter(
        (workspace) =>
            (workspace.name ?? "").toLowerCase().includes(q) ||
            workspace.id.toLowerCase().includes(q),
    );
});

/**
 * task-38 ③：最近的独立会话。`api.getWorkspacelessSessions()` = `GET /sessions?scope=workspaceless`
 * 加**显式空** `X-Workspace-Id`（独立会话本来就没有工作区上下文，见 `api.ts` 该方法注释）。
 *
 * <p>条数上限 5 是产品口径（详情页是索引，不是会话列表的第二份实现）；排序按 `updatedAt` 降序，
 * 缺时间戳的排在最后（不能用 `Date.parse` 静默当 0，那会把"没有时间"排成"最旧"）。</p>
 */
const RECENT_STANDALONE_LIMIT = 5;
const standaloneSessions = ref<SessionResponse[]>([]);
const standaloneOpen = ref(false);

async function loadStandaloneSessions(): Promise<void> {
    try {
        const page = await api.getWorkspacelessSessions();
        standaloneSessions.value = (page.sessions ?? [])
            .filter((session) => !session.archived)
            .slice()
            .sort((left, right) => (right.updatedAt ?? "").localeCompare(left.updatedAt ?? ""))
            .slice(0, RECENT_STANDALONE_LIMIT);
    } catch (cause) {
        logger.warn("Load workspaceless sessions failed", cause);
        standaloneSessions.value = [];
    }
}

async function openWorkspace(workspace: ApiWorkspace): Promise<void> {
    if (selecting.value) return;
    selecting.value = workspace.id;
    try {
        writeTabWorkspace(workspace);
        await router.push(workspacePath(workspace.id));
    } catch (cause) {
        logger.error("Open workspace failed", cause);
        error.value = presentCauseError(t, cause, t("workspacePicker.openFailed")).copy;
    } finally {
        selecting.value = null;
    }
}

/** 重新拉取列表（空态建完后要让新工作区出现在列表里，再进入它）。 */
async function refreshWorkspaces(): Promise<void> {
    try {
        workspaces.value = await api.listWorkspaces();
    } catch (cause) {
        logger.error("Load workspaces failed", cause);
        error.value = presentCauseError(t, cause, t("workspacePicker.loadFailed")).copy;
    }
}

/**
 * PLAN-0614 T2.1：刚在工作区对话框里建成 → 刷新列表 → 直接进入新工作区。
 * 进入失败（比如 CP 还不可用）时保留列表态，用户可以再点一次，而不是白屏。
 */
async function handleCreated(workspaceId: string): Promise<void> {
    createOpen.value = false;
    await refreshWorkspaces();
    const created: ApiWorkspace =
        workspaces.value.find((item) => item.id === workspaceId) ??
        ({ id: workspaceId } as ApiWorkspace);
    await openWorkspace(created);
}

/**
 * task-38 ②：新建独立会话**复用左栏那个对话框**（同一个 `StandaloneSessionDialog`），只把
 * "建成之后去哪"换成独立会话地址 —— 选主体的逻辑（0/1/多个三态）不复制第二份。
 */
function handleStandaloneCreated(sessionId: string): void {
    standaloneOpen.value = false;
    void router.push(standaloneChatPath(sessionId));
}

function openStandalone(sessionId: string): void {
    void router.push(standaloneChatPath(sessionId));
}

/** task-1132 / A-02：卡面用名称 + 短标识区分同名工作区；完整 UUID 只在「详情」展开后出现。
 *  task-1533：原先此处自截前缀是独立一套口径，现统一走 `shortId()`。 */
function workspaceCode(id: string): string {
    return shortId(id);
}

function workspaceRoleLabel(role: string | undefined): string {
    switch (role) {
        case "OWNER":
            return t("workspacePicker.roleOwner");
        case "EDITOR":
            return t("workspacePicker.roleEditor");
        case "VIEWER":
            return t("workspacePicker.roleViewer");
        default:
            // 未知角色不猜中文：宁可退回 wire 值，也不把权限说错。
            return role ?? "";
    }
}

/**
 * 全局跳转都是**不需要工作区上下文**的全局路由（刻意不拼 workspaceId）。
 * 移动端没有 GlobalRail，本页是未选工作区时的首页，因此日历 / 消息 / 自动化任务总览
 * 必须和成员 / 资源 / 设置一样从这里可点到达。
 */
function goGlobal(path: string): void {
    void router.push(path);
}

onMounted(async () => {
    // BL-172: this view must never be able to sit on the loading state forever.
    // The old early-return branch below redirected and returned *before* the `finally`
    // that clears `loading`, so a bounce-back (WorkspaceView answers 400
    // WORKSPACE_CONTEXT_CONFLICT / fails its authorization check and returns here per
    // PLAN-0608 C′) showed "正在加载工作区…" indefinitely — an empty picker with a
    // perfectly healthy `GET /workspaces`. Clearing the context before redirecting also
    // matters: `readTabWorkspaceId()` would still be set, so the next mount would take
    // the same branch again (bounce loop).
    // H4-c: an explicit picker entry is the user's intent to see the list. The
    // router guard already skips restoration for it; this component must not
    // re-introduce the same restore via its mount-time tab-context redirect.
    const existing = isExplicitPickerEntry(route) ? null : readTabWorkspaceId();
    if (existing) {
        clearTabWorkspace();
        try {
            await router.replace({
                name: "workbench-workspace",
                params: { workspaceId: existing },
            });
            return;
        } catch (cause) {
            logger.error(
                "Workspace picker redirect failed: " +
                    (cause instanceof Error ? cause.message : String(cause)),
            );
            // Fall through to the list: the redirect target was unusable.
        }
    }
    try {
        // task-38 ③：两块数据互相独立 —— 工作区失败不影响会话索引，反之亦然（各自 try/catch）。
        await Promise.all([refreshWorkspaces(), loadStandaloneSessions()]);
    } finally {
        loading.value = false;
    }
});
</script>

<template>
    <div class="mx-auto flex w-full max-w-3xl flex-col gap-6 p-6" data-testid="workspace-picker">
        <!--
            task-537：链接无效必须说清「这是链接的问题、不是你没有工作区」，并给下一步。
            放在标题上方而不是 toast：toast 会消失，而用户此刻正需要知道**为什么**回到了列表页。
        -->
        <div
            v-if="invalidWorkspaceLink"
            data-testid="workspace-invalid-id"
            role="alert"
            class="rounded-lg border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-sm"
        >
            <p class="font-medium">{{ t("workspacePicker.invalidLinkTitle") }}</p>
            <p class="mt-1 text-muted-foreground">{{ t("workspacePicker.invalidLinkHint") }}</p>
            <button
                type="button"
                data-testid="workspace-invalid-id-dismiss"
                class="mt-2 rounded-md border px-2.5 py-1 text-xs transition-colors hover:bg-accent"
                @click="invalidWorkspaceLink = false"
            >
                {{ t("workspacePicker.invalidLinkDismiss") }}
            </button>
        </div>

        <!-- ① 页头 + 主操作。task-38：本页是「工作台详情页」，标题不再只是「选择工作区」。 -->
        <header class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0 space-y-1">
                <h1 class="text-lg font-semibold">{{ t("workspacePicker.workbenchTitle") }}</h1>
                <p class="text-sm text-muted-foreground">
                    {{ t("workspacePicker.workbenchSubtitle") }}
                </p>
                <!--
                BL-540：副标题原文是「你的账号属于多个工作区」，单工作区账号看到的就是假话。
                选择面本来只在「需要一个选择动作」时才有意义，所以按事实条件渲染：只有真的
                多于一个工作区才说这句话（0 个走空态、1 个只剩标题、加载/失败时也不预先断言）。
            -->
                <p v-if="workspaces.length > 1" class="text-sm text-muted-foreground">
                    {{ t("workspacePicker.subtitle") }}
                </p>
            </div>
            <!--
                task-38 ②：主操作两枚。**新建工作区只在已有工作区时出现在这里** —— 0 个工作区时
                同一个动作由空态里的「创建你的第一个工作区」承担（既有 testid
                `workspace-picker-create`，plan-0631-color 在捏它的样式），两处同时给入口就是
                「语义重复的第二个入口」（DEV-011 五维）。
            -->
            <div
                class="flex shrink-0 flex-wrap items-center gap-2"
                data-testid="workspace-picker-actions"
            >
                <button
                    type="button"
                    class="inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 text-sm text-primary-foreground transition-colors hover:bg-primary/90"
                    data-testid="workspace-picker-new-session"
                    @click="standaloneOpen = true"
                >
                    <MessageSquarePlus class="size-4" aria-hidden="true" />
                    {{ t("workspacePicker.newSession") }}
                </button>
                <!-- task-169 / F-02：有工作区时也要有一个「新建」入口（原先只有空态才有）。 -->
                <button
                    v-if="!loading && !error && workspaces.length > 0"
                    type="button"
                    class="shrink-0 rounded-lg border px-3 py-1.5 text-sm transition-colors hover:bg-accent"
                    data-testid="workspace-picker-new"
                    @click="createOpen = true"
                >
                    {{ t("workspacePicker.create") }}
                </button>
            </div>
        </header>

        <!-- ③ 最近的独立会话：空/失败整块不渲染（索引不是主路径）。 -->
        <section
            v-if="standaloneSessions.length > 0"
            class="space-y-2"
            data-testid="workspace-picker-standalone"
        >
            <h2 class="text-sm font-medium">{{ t("workspacePicker.recentStandalone") }}</h2>
            <ul class="flex flex-col gap-1.5">
                <li v-for="session in standaloneSessions" :key="session.id">
                    <button
                        type="button"
                        class="flex w-full items-center justify-between gap-3 rounded-lg border px-3 py-2 text-left text-sm transition-colors hover:bg-accent"
                        :data-testid="`workspace-picker-standalone-item-${session.id}`"
                        @click="openStandalone(session.id)"
                    >
                        <span class="min-w-0 truncate">{{ session.title || session.id }}</span>
                        <span class="shrink-0 text-xs text-muted-foreground">
                            {{ t("workspacePicker.standaloneEntry") }}
                        </span>
                    </button>
                </li>
            </ul>
        </section>

        <!-- ② 已有的工作区：列表 / 搜索 / 空态，既有 testid 与语义全部保留。 -->
        <section class="space-y-3">
            <h2 class="text-sm font-medium">{{ t("workspacePicker.title") }}</h2>
            <p v-if="loading" class="text-sm text-muted-foreground">
                {{ t("workspacePicker.loading") }}
            </p>
            <div v-else-if="error" class="text-sm text-destructive" role="alert">
                <p>{{ error }}</p>
            </div>
            <template v-else>
                <input
                    v-if="workspaces.length > 1"
                    v-model="query"
                    type="search"
                    :placeholder="t('workspacePicker.searchPlaceholder')"
                    :aria-label="t('workspacePicker.searchPlaceholder')"
                    data-testid="workspace-picker-search"
                    class="w-full rounded-lg border bg-background px-3 py-2 text-sm"
                />
                <Empty v-if="workspaces.length === 0" data-testid="workspace-picker-empty">
                    <EmptyHeader>
                        <EmptyMedia variant="icon">
                            <FolderPlus class="size-4" aria-hidden="true" />
                        </EmptyMedia>
                        <EmptyTitle>{{ t("workspacePicker.empty") }}</EmptyTitle>
                    </EmptyHeader>
                    <EmptyContent>
                        <!--
                PLAN-0631 反馈②（注意力预算 2026-11-03 用户裁定）：「新建工作区」低频、
                可逆、位置固定，不配主按钮层级 —— 降级为中性 ghost（透明底 + 1px 边 +
                常规字重），不用 --action 填充。对话框里的「创建」确认按钮保持主层级。
            -->
                        <button
                            type="button"
                            class="rounded-lg border px-4 py-2.5 text-sm font-normal text-foreground transition-colors hover:bg-accent"
                            data-testid="workspace-picker-create"
                            @click="createOpen = true"
                        >
                            {{ t("workspacePicker.createFirst") }}
                        </button>
                    </EmptyContent>
                </Empty>

                <!-- 搜索无结果 ≠ 没有工作区：给「清除搜索」出口，别让用户以为数据没了。 -->
                <div
                    v-else-if="filteredWorkspaces.length === 0"
                    class="flex items-center justify-between gap-3 rounded-lg border-dashed border px-4 py-3"
                    data-testid="workspace-picker-search-empty"
                >
                    <p class="text-sm text-muted-foreground">
                        {{ t("workspacePicker.searchEmpty") }}
                    </p>
                    <button
                        type="button"
                        class="shrink-0 text-sm underline underline-offset-4"
                        data-testid="workspace-picker-clear-search"
                        @click="query = ''"
                    >
                        {{ t("workspacePicker.clearSearch") }}
                    </button>
                </div>

                <ul v-else class="flex flex-col gap-2">
                    <li v-for="workspace in filteredWorkspaces" :key="workspace.id">
                        <div class="rounded-lg border">
                            <button
                                type="button"
                                class="flex w-full items-center justify-between rounded-lg px-4 py-3 text-left transition-colors hover:bg-accent disabled:opacity-50"
                                :disabled="selecting !== null"
                                :data-testid="`workspace-picker-item-${workspace.id}`"
                                @click="openWorkspace(workspace)"
                            >
                                <span class="flex min-w-0 flex-col">
                                    <span class="truncate text-sm font-medium">{{
                                        workspace.name || workspaceCode(workspace.id)
                                    }}</span>
                                    <span class="text-xs text-muted-foreground">{{
                                        t("workspacePicker.shortId", {
                                            code: workspaceCode(workspace.id),
                                        })
                                    }}</span>
                                </span>
                                <span
                                    v-if="workspace.workspaceRole"
                                    class="shrink-0 text-xs text-muted-foreground"
                                >
                                    {{ workspaceRoleLabel(workspace.workspaceRole) }}
                                </span>
                            </button>
                            <!-- task-1132 / A-02：完整 UUID 收进原生 details（键盘可达、无额外状态）。 -->
                            <details class="border-t px-4 py-1.5 text-xs text-muted-foreground">
                                <summary class="cursor-pointer select-none">
                                    {{ t("workspacePicker.details") }}
                                </summary>
                                <p
                                    class="mt-1 break-all"
                                    :data-testid="`workspace-picker-id-${workspace.id}`"
                                >
                                    {{ t("workspacePicker.fullIdLabel") }}:
                                    <code>{{ workspace.id }}</code>
                                </p>
                            </details>
                        </div>
                    </li>
                </ul>
            </template>
        </section>

        <!-- ④ 全局跳转索引：href 是可直接断言的事实；移动端首页依赖这一组入口。 -->
        <nav
            class="flex flex-wrap items-center gap-4 border-t pt-4 text-sm"
            data-testid="workspace-picker-links"
            :aria-label="t('workspacePicker.linksTitle')"
        >
            <a
                :href="CALENDAR_PATH"
                data-testid="workspace-picker-link-calendar"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal(CALENDAR_PATH)"
            >
                <CalendarDays class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkCalendar") }}
            </a>
            <a
                :href="NOTIFICATIONS_PATH"
                data-testid="workspace-picker-link-messages"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal(NOTIFICATIONS_PATH)"
            >
                <Inbox class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkMessages") }}
            </a>
            <a
                :href="SCHEDULED_TASKS_PATH"
                data-testid="workspace-picker-link-scheduled-tasks"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal(SCHEDULED_TASKS_PATH)"
            >
                <ListChecks class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkAutomations") }}
            </a>
            <a
                href="/members"
                data-testid="workspace-picker-link-members"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal('/members')"
            >
                <Users class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkMembers") }}
            </a>
            <a
                href="/resources"
                data-testid="workspace-picker-link-resources"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal('/resources')"
            >
                <Boxes class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkResources") }}
            </a>
            <a
                href="/settings"
                data-testid="workspace-picker-link-settings"
                class="inline-flex items-center gap-1.5 text-muted-foreground transition-colors hover:text-foreground"
                @click.prevent="goGlobal('/settings')"
            >
                <Settings class="size-4" aria-hidden="true" />
                {{ t("workspacePicker.linkSettings") }}
            </a>
        </nav>

        <!-- PLAN-0614 T2.1：空态入口复用既有创建对话框（不新增页面/路由）。 -->
        <WorkspaceCreateDialog
            :open="createOpen"
            @close="createOpen = false"
            @created="handleCreated"
        />
        <!-- task-38 ②：独立会话对话框与左栏「新建会话（独立）」是同一个组件。 -->
        <StandaloneSessionDialog
            :show="standaloneOpen"
            @close="standaloneOpen = false"
            @created="handleStandaloneCreated"
        />
    </div>
</template>
