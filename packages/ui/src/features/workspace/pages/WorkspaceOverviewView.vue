<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { ArrowRight, Users } from "@lucide/vue";
import { api } from "../../../composables/api";
import type { WorkspaceEnvironment } from "../../../types";
import { useAuthStore } from "../../../stores/auth";
import { useSessionStore } from "../../../stores/session";
import { logger } from "../../../lib/logger";
import { formatDateTime } from "../../../lib/dateFormat";
import {
    workspaceMembersPath,
    workspaceEnvironmentPath,
    workspaceSettingsPath,
} from "../../../lib/routes";
import { workspaceDisplayDescription } from "../../../lib/workspaceName";
import { useEnvironmentLabels } from "../composables/useEnvironmentLabels";
import { useWorkspaceNav } from "../composables/useWorkspaceNav";
import { statusMetaFor } from "../lib/environmentLabels";
import { Badge } from "@/components/ui/badge";
import WorkspaceSessionsIndex from "./WorkspaceSessionsIndex.vue";
import { projectWorkspaceSessions, workspaceSessionSource } from "./workspaceSessionProjection";

/**
 * 工作区根页：只读**概览**（task-1564 / D-1963）。
 *
 * <p><b>它回答三个问题</b>：这是什么工作区（名称/描述/身份）、里面有什么（成员数、会话数）、
 * 跑得好不好（环境状态一句话）。主 CTA 新建会话，最近会话只做可点击索引，其余明细各自跳原页。</p>
 *
 * <p><b>三条边界（卡面要求 3/4）</b>：</p>
 * <p>① **只读**：名称/描述不放编辑表单，编辑入口跳「设置」。概览不该是第二个可写面。</p>
 * <p>② **摘要即止**：环境只给状态徽标 + 一句话；成员区分人类、智能体和系统预置守卫（明细归「成员」页）；
 * 会话只给数量 + 最近一条时间，列表只保留最近会话索引。三处明细页保持各自权威，本页只做指针 ——
 * 这是「不得引入第三处重复」的落地。</p>
 * <p>③ **不新增聚合端点**：四个摘要位各打一个**既有**端点（环境 / 成员 / 智能体 / 会话），
 * 名称与描述直接读 `auth.workspace` 投影（进入工作区时已拉过）。前端不拼聚合、CP 不加新面。</p>
 *
 * <p><b>状态人话为什么复用 `useEnvironmentLabels`</b>：徽标样式与「未知状态」兜底在环境页与
 * 本页必须逐字一致（`statusMetaFor` + `statusLabel` 同一实现）。在这页另写一套映射，
 * 同一工作区会在两页读出两种措辞 —— 那正是「第三处重复」要防的形态。</p>
 */
const router = useRouter(),
    auth = useAuthStore(),
    sessionStore = useSessionStore(),
    { t } = useI18n(),
    { statusLabel } = useEnvironmentLabels();
const emit = defineEmits<{ "new-session": []; "open-session": [sessionId: string] }>();

const { workspaceId, workspaceName } = useWorkspaceNav(() => auth.currentWorkspaceId || "");

/**
 * 身份投影：只在 id 对得上时采用 tab 上下文（与 `useWorkspaceNav` 面包屑同一条判据），
 * 否则首帧会读出「地址是 A、名字写 B」。
 */
const identity = computed(() => {
    const current = auth.workspace;
    if (current && current.id === workspaceId.value) return current;
    return null;
});
const workspaceDescription = computed(() =>
    workspaceDisplayDescription(
        identity.value?.description,
        t("workspace.overviewSeededDefaultDescription"),
    ),
);

const environment = ref<WorkspaceEnvironment | null>(null),
    environmentFailed = ref(false),
    environmentLoading = ref(true),
    memberCount = ref<number | null>(null),
    agentCount = ref<number | null>(null),
    guardCount = ref<number | null>(null),
    membersFailed = ref(false),
    membersLoading = ref(true);

/** 四路读数是**独立**的：任一失败只让那一格说「读不到」，不把整页打成错误态。 */
async function loadEnvironment(): Promise<void> {
    const id = workspaceId.value;
    if (!id) return;
    environmentFailed.value = false;
    environmentLoading.value = true;
    try {
        environment.value = await api.getWorkspaceEnvironment(id);
    } catch (cause) {
        environmentFailed.value = true;
        logger.warn("Overview: environment summary failed", cause);
    } finally {
        environmentLoading.value = false;
    }
}

async function loadMembers(): Promise<void> {
    const id = workspaceId.value;
    if (!id) return;
    membersFailed.value = false;
    membersLoading.value = true;
    try {
        memberCount.value = (await api.listWorkspaceMembers(id)).length;
    } catch (cause) {
        membersFailed.value = true;
        memberCount.value = null;
        logger.warn("Overview: member summary failed", cause);
    }
    try {
        // 与成员页采用相同的绑定与启用判据；来源区分系统预置守卫。
        const agents = await api.getWorkspaceAgents(id);
        const active = agents.filter((agent) => agent.bound === true && agent.disabled !== true);
        agentCount.value = active.filter((agent) => agent.origin === "USER").length;
        guardCount.value = active.filter((agent) => agent.origin === "SYSTEM_PRESET").length;
    } catch (cause) {
        membersFailed.value = true;
        agentCount.value = null;
        guardCount.value = null;
        logger.warn("Overview: agent summary failed", cause);
    } finally {
        membersLoading.value = false;
    }
}

/**
 * 会话摘要 = **响应式派生**，本页不自己发请求。
 *
 * <p>会话投影由应用壳（`App.vue` 启动时 `loadSessions()`）与左栏分组共同维护；概览只读本工作区
 * 的切片。若改成「挂载时快照一次」，壳层那笔请求尚未落地时本页会读到 0（实测首帧
 * `sessionCount=0`）；若再补一笔 `GET /sessions`，同一屏就会请求两次。所以与投影同源、随它更新。</p>
 */
const workspaceSessions = computed(() => {
    const id = workspaceId.value;
    const live = sessionStore.sessions.filter((session) => session.workspaceId === id);
    return workspaceSessionSource(live, sessionStore.sessionsByWorkspace[id] ?? []);
});
const sessionProjection = computed(() => projectWorkspaceSessions(workspaceSessions.value));
const sessionCount = computed(() => sessionProjection.value.mainSessions.length);
const delegatedSessionCount = computed(() => sessionProjection.value.delegatedSessions.length);
const lastSessionAt = computed(() =>
    sessionProjection.value.mainSessions.reduce<string | null>((latestAt, session) => {
        const at = session.updatedAt || session.createdAt;
        return !latestAt || (at && at > latestAt) ? at : latestAt;
    }, null),
);

async function loadAll(): Promise<void> {
    if (!workspaceId.value) return;
    // 身份投影兜底：直连/刷新本页时 tab 上下文可能还没有该工作区（与环境页同形）。
    if (!identity.value) await auth.selectWorkspace(workspaceId.value).catch(() => null);
    await Promise.all([loadEnvironment(), loadMembers()]);
}

onMounted(loadAll);
watch(workspaceId, loadAll);

/** 环境状态一句话：样式与兜底都走环境页同一实现；失败时明说「读不到」而不是伪装正常。 */
const environmentBadge = computed(() => {
    if (environmentFailed.value) {
        return {
            cls: statusMetaFor("unknown").cls,
            text: t("workspace.overviewEnvironmentUnavailable"),
        };
    }
    if (!environment.value) return null;
    return {
        cls: statusMetaFor(environment.value.status).cls,
        text: statusLabel(environment.value.status),
    };
});

/** 执行模式只做「徽标旁边那句补充」，明细在「环境」页（本页不复制存储/Job 卡片）。 */
const executionModeText = computed(() => {
    const env = environment.value;
    if (!env) return "";
    switch ((env.executionMode || "").toLowerCase()) {
        case "docker":
            return t("workspace.environmentExecutionMode.docker");
        case "windows-mxc":
            return t("workspace.environmentExecutionMode.windowsMxc");
        case "windows-host":
            return t("workspace.environmentExecutionMode.windowsHost");
        default:
            return t("workspace.environmentExecutionModeUnknown");
    }
});

/** 能力位（不是角色名）：`canViewMembers === false` 时概览不显示成员计数，只给指路。 */
const canViewMembers = computed(() => auth.canViewMembers !== false);

const lastSessionText = computed(() => {
    if (sessionCount.value === 0) return t("workspace.overviewSessionNoHistory");
    return formatDateTime(lastSessionAt.value, t("workspace.overviewSessionTimeUnknown"));
});

const membersPath = computed(() => workspaceMembersPath(workspaceId.value));
const environmentPath = computed(() => workspaceEnvironmentPath(workspaceId.value));
const settingsPath = computed(() => workspaceSettingsPath(workspaceId.value));
</script>

<template>
    <section
        class="min-h-full bg-background px-4 py-8 sm:px-8"
        data-testid="workspace-overview-page"
    >
        <div class="mx-auto w-full max-w-6xl" data-testid="workspace-overview-content">
            <header class="border-b pb-5">
                <p class="text-xs font-medium tracking-widest text-muted-foreground">
                    {{ t("workspaceNav.breadcrumbLabel") }}
                </p>
                <h1
                    data-testid="workspace-overview-title"
                    class="mt-2 text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ workspaceName }}
                </h1>
                <p
                    v-if="workspaceDescription"
                    data-testid="workspace-overview-description"
                    class="mt-1 max-w-3xl text-sm text-muted-foreground"
                >
                    {{ workspaceDescription }}
                </p>
                <p v-else class="mt-1 text-sm text-muted-foreground">
                    {{ t("workspace.overviewNoDescription") }}
                </p>
                <div class="mt-3 flex flex-wrap items-center gap-2">
                    <button
                        type="button"
                        data-testid="workspace-overview-open-sessions"
                        class="inline-flex shrink-0 items-center gap-1.5 rounded bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        @click="emit('new-session')"
                    >
                        {{ t("sidebar.newChat") }}
                        <ArrowRight class="size-4" aria-hidden="true" />
                    </button>
                    <button
                        type="button"
                        data-testid="workspace-overview-edit"
                        class="rounded border px-3 py-1.5 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        @click="router.push(settingsPath)"
                    >
                        {{ t("workspace.overviewEditEntry") }}
                    </button>
                </div>
                <div
                    v-if="$slots['primary-notice']"
                    data-testid="workspace-overview-primary-notice"
                    class="max-w-3xl"
                >
                    <slot name="primary-notice" />
                </div>
            </header>

            <div
                class="mt-6 grid min-w-0 grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-[repeat(3,minmax(0,1fr))]"
                data-testid="workspace-overview-summaries"
            >
                <!-- 摘要一：执行环境（明细归「环境」页） -->
                <article class="rounded-lg border p-5" data-testid="workspace-overview-environment">
                    <div class="flex items-center justify-between gap-2">
                        <h2 class="text-sm font-medium">
                            {{ t("workspace.environmentState") }}
                        </h2>
                        <button
                            type="button"
                            class="text-xs text-muted-foreground underline-offset-4 hover:underline"
                            @click="router.push(environmentPath)"
                        >
                            {{ t("workspace.overviewSeeDetail") }}
                        </button>
                    </div>
                    <div class="mt-3 flex flex-wrap items-center gap-2">
                        <Badge
                            v-if="environmentBadge"
                            variant="outline"
                            :class="environmentBadge.cls"
                            :data-value="environment?.status ?? 'unknown'"
                            data-testid="workspace-overview-environment-status"
                        >
                            {{ environmentBadge.text }}
                        </Badge>
                        <span v-else class="text-xs text-muted-foreground">
                            {{ t("workspace.environmentLoading") }}
                        </span>
                    </div>
                    <p
                        v-if="environment"
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="workspace-overview-execution-mode"
                    >
                        {{ t("workspace.overviewExecutionModeLine", { mode: executionModeText }) }}
                    </p>
                </article>

                <!-- 摘要二：成员数（明细归「成员」页；VIEWER 不渲染计数） -->
                <article class="rounded-lg border p-5" data-testid="workspace-overview-members">
                    <div class="flex items-center justify-between gap-2">
                        <h2 class="flex items-center gap-1.5 text-sm font-medium">
                            <Users class="size-4 text-muted-foreground" aria-hidden="true" />
                            {{ t("workspace.overviewMembersHeading") }}
                        </h2>
                        <button
                            v-if="canViewMembers"
                            type="button"
                            class="text-xs text-muted-foreground underline-offset-4 hover:underline"
                            @click="router.push(membersPath)"
                        >
                            {{ t("workspace.overviewSeeDetail") }}
                        </button>
                    </div>
                    <dl
                        v-if="canViewMembers"
                        class="mt-3 flex flex-wrap gap-8"
                        data-testid="workspace-overview-member-counts"
                    >
                        <div>
                            <dt class="text-xs text-muted-foreground">
                                {{ t("orgMembers.kindHuman") }}
                            </dt>
                            <dd
                                class="mt-0.5 text-xl font-semibold tabular-nums"
                                data-testid="workspace-overview-human-count"
                            >
                                {{
                                    membersLoading && memberCount === null
                                        ? t("workspace.overviewLoadingCount")
                                        : (memberCount ?? "—")
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">
                                {{ t("orgMembers.kindAgent") }}
                            </dt>
                            <dd
                                class="mt-0.5 text-xl font-semibold tabular-nums"
                                data-testid="workspace-overview-agent-count"
                            >
                                {{
                                    membersLoading && agentCount === null
                                        ? t("workspace.overviewLoadingCount")
                                        : (agentCount ?? "—")
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">
                                {{ t("workspace.overviewGuardCount") }}
                            </dt>
                            <dd
                                class="mt-0.5 text-xl font-semibold tabular-nums"
                                data-testid="workspace-overview-guard-count"
                            >
                                {{
                                    membersLoading && guardCount === null
                                        ? t("workspace.overviewLoadingCount")
                                        : (guardCount ?? "—")
                                }}
                            </dd>
                        </div>
                    </dl>
                    <p
                        v-else
                        class="mt-3 text-xs text-muted-foreground"
                        data-testid="workspace-overview-members-hidden"
                    >
                        {{ t("workspace.overviewMembersHidden") }}
                    </p>
                    <p v-if="membersFailed" class="mt-2 text-xs text-amber-700 dark:text-amber-300">
                        {{ t("workspace.overviewLoadFailed") }}
                    </p>
                </article>

                <!-- 摘要三：最近会话（概览只给摘要和最近会话索引） -->
                <article class="rounded-lg border p-5" data-testid="workspace-overview-sessions">
                    <div class="flex items-center justify-between gap-2">
                        <h2 class="text-sm font-medium">
                            {{ t("workspace.overviewSessionsHeading") }}
                        </h2>
                    </div>
                    <div class="mt-3">
                        <p
                            class="text-xl font-semibold tabular-nums"
                            data-testid="workspace-overview-session-count"
                        >
                            {{ sessionCount }}
                        </p>
                        <p
                            class="mt-1 text-xs text-muted-foreground"
                            data-testid="workspace-overview-session-last"
                        >
                            {{ lastSessionText }}
                        </p>
                        <p
                            v-if="delegatedSessionCount > 0"
                            class="mt-1 text-xs text-muted-foreground"
                            data-testid="workspace-overview-delegated-session-count"
                        >
                            {{
                                t("workspace.agentDelegatedCount", { count: delegatedSessionCount })
                            }}
                        </p>
                    </div>
                </article>
            </div>

            <section class="mt-6" data-testid="workspace-overview-recent-sessions">
                <WorkspaceSessionsIndex
                    :workspace-id="workspaceId"
                    :limit="8"
                    @open="emit('open-session', $event)"
                />
            </section>
        </div>
    </section>
</template>
