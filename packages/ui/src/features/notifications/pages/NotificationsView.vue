<script setup lang="ts">
/**
 * task-1579 / D-1964（A1+A2）：全局「消息」页。
 *
 * 只做两件事，且都复用既有按人读面：
 * - 待答问题：`useUserQuestionsStore`（`GET /api/v1/user-questions`，按人、仅 pending）；
 * - 待审批：`useAgentStore.pendingApprovalSummaries`（`GET /api/v1/approvals/pending`，
 *   按人、按会话汇总），**轮询归 `AppLayout` 既有那一套**，本页只读它的结果，不起第二个轮询。
 *
 * 权限口径：两条读面都以 `isAuthenticated()` + addressee/自身过滤为准，
 * 本页不做角色名特判；403 走「空 + 可读说明」，不泄露某条是否存在。
 *
 * 点击一条 = 落到**会话**（`/workbench/<ws>/session/<sid>`）。
 * 公告深链统一消费 `?focus=announcement:<id>`；旧 `announcementId` 只作为
 * `parseFocusTarget` 的一次兼容输入，页面本身不再另造协议。
 */
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { Megaphone, Plus, RefreshCw, MessageCircleQuestion, ShieldCheck } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { storeToRefs } from "pinia";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";
import { useAgentStore } from "../../../stores/agent";
import { useSessionStore } from "../../../stores/session";
import { formatDateTime } from "../../../lib/dateFormat";
import { presentCauseError } from "../../../lib/errorMessages";
import { shortId } from "../../../lib/shortId";
import { standaloneChatPath, workspaceSessionPath } from "../../../lib/routes";
import { entityRoute } from "../../../lib/entityRoutes";
import { request, workspaceHeaders } from "../../../composables/api";
import { useFocusTarget } from "../../../composables/useFocusTarget";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import UserQuestionCard from "../../workspace/components/UserQuestionCard.vue";
import DecisionGapAlert from "../components/DecisionGapAlert.vue";
import NotificationAnnouncementRow from "../components/NotificationAnnouncementRow.vue";
import SecurityNoticeRow from "../components/SecurityNoticeRow.vue";
import { SECURITY_NOTICE_TEXT_KEYS, useSecurityNotices } from "../useSecurityNotices";
import { questionErrorKey } from "../../workspace/composables/userQuestionError";
import type { UserQuestionView } from "../../../types/userQuestion";

const { t } = useI18n();
const router = useRouter();
const route = useRoute();

const questions = useUserQuestionsStore();
const agent = useAgentStore();
const sessionStore = useSessionStore();
const securityNotices = useSecurityNotices();
const securityUnreadCount = securityNotices.unreadCount;
const { items, loading, error, forbidden } = storeToRefs(questions);
const { items: securityRows } = securityNotices;
const { pendingApprovalSummaries, pendingApprovalsLoading, pendingApprovalsError } =
    storeToRefs(agent);

const submittingId = ref<string | null>(null);
const errorById = ref<Record<string, string>>({});
/** 会话 → workspaceId 的解析缓存（`UserQuestionView` 不带 workspaceId，需再读一次会话）。 */
const workspaceBySessionId = ref<Record<string, string | null>>({});
const resolvingSession = ref<string | null>(null);

type AnnouncementChannel = "broadcast" | "discussion" | "system" | "incident";
type AnnouncementVisibility = "private" | "workspace" | "instance";
type AnnouncementNotify = "none" | "digest" | "immediate";
type AnnouncementSubscription = "all" | "mentions" | "digest" | "none";

interface AnnouncementRef {
    type: string;
    id: string;
}

interface AnnouncementRow {
    id: string;
    workspaceId: string | null;
    channel: AnnouncementChannel;
    title: string;
    body: string;
    visibility: AnnouncementVisibility;
    notify: AnnouncementNotify;
    authorId: string;
    authorType: "human" | "agent";
    mentions: string[];
    refs: AnnouncementRef[];
    createdAt: string;
    read: boolean;
}

interface SubscriptionRow {
    channel: AnnouncementChannel;
    subscription: AnnouncementSubscription;
}

interface WorkspaceOption {
    id: string;
    name: string;
}

const CHANNEL_LABEL_KEYS: Record<AnnouncementChannel, string> = {
    broadcast: "userQuestions.announcements.channelBroadcast",
    discussion: "userQuestions.announcements.channelDiscussion",
    system: "userQuestions.announcements.channelSystem",
    incident: "userQuestions.announcements.channelIncident",
};
const CHANNEL_OPTIONS: AnnouncementChannel[] = ["broadcast", "discussion", "incident"];
const VISIBILITY_LABEL_KEYS: Record<AnnouncementVisibility, string> = {
    private: "userQuestions.announcements.visibilityPrivate",
    workspace: "userQuestions.announcements.visibilityWorkspace",
    instance: "userQuestions.announcements.visibilityInstance",
};
const VISIBILITY_OPTIONS: AnnouncementVisibility[] = ["private", "workspace", "instance"];
const NOTIFY_LABEL_KEYS: Record<AnnouncementNotify, string> = {
    none: "userQuestions.announcements.notifyNone",
    digest: "userQuestions.announcements.notifyDigest",
    immediate: "userQuestions.announcements.notifyImmediate",
};
const NOTIFY_OPTIONS: AnnouncementNotify[] = ["none", "digest", "immediate"];
const SUBSCRIPTION_LABEL_KEYS: Record<AnnouncementSubscription, string> = {
    all: "userQuestions.announcements.subscriptionAll",
    mentions: "userQuestions.announcements.subscriptionMentions",
    digest: "userQuestions.announcements.subscriptionDigest",
    none: "userQuestions.announcements.subscriptionNone",
};
const SUBSCRIPTION_OPTIONS: AnnouncementSubscription[] = ["all", "mentions", "digest", "none"];

const announcementRows = ref<AnnouncementRow[] | null>(null);
const announcementLoading = ref(false);
const announcementError = ref("");
const subscriptions = ref<SubscriptionRow[]>([]);
const subscriptionBusy = ref<AnnouncementChannel | "">("");
const expandedAnnouncements = ref<Set<string>>(new Set());
const { highlightedId: highlightedAnnouncementId } = useFocusTarget({
    kind: "announcement",
    query: () => route.query,
    ready: () => announcementRows.value !== null && !announcementLoading.value,
    selector: (id) => `[data-announcement-id="${CSS.escape(id)}"]`,
    onApply: (id) => {
        const row = announcementRows.value?.find((item) => item.id === id);
        if (!row) return;
        const next = new Set(expandedAnnouncements.value);
        next.add(id);
        expandedAnnouncements.value = next;
        if (!row.read) void markAnnouncementRead(row);
    },
});
const showAnnouncementComposer = ref(false);
const publishBusy = ref(false);
const publishError = ref("");
const workspaceOptions = ref<WorkspaceOption[]>([]);
const publishForm = ref({
    workspaceId: "",
    channel: "broadcast" as AnnouncementChannel,
    title: "",
    body: "",
    visibility: "workspace" as AnnouncementVisibility,
    notify: "immediate" as AnnouncementNotify,
});

const questionRows = computed(() => items.value ?? []);
const approvalRows = computed(() => pendingApprovalSummaries.value);
const approvalTotal = computed(() =>
    approvalRows.value.reduce((total, row) => total + row.count, 0),
);
const visibleAnnouncements = computed(() => announcementRows.value ?? []);

/** 两路都「还没加载」才算 loading；任何一路有数据就按已有数据渲染。 */
const pageLoading = computed(
    () =>
        (loading.value && items.value === null) ||
        (pendingApprovalsLoading.value && approvalRows.value.length === 0) ||
        (securityNotices.loading.value && securityRows.value === null),
);
/** 一条都没有、且两路都成功读完 ⇒ 真空（与「还没加载」区分开）。 */
const pageEmpty = computed(
    () =>
        !pageLoading.value &&
        !error.value &&
        !pendingApprovalsError.value &&
        !securityNotices.error.value &&
        !securityNotices.forbidden.value &&
        questionRows.value.length === 0 &&
        approvalRows.value.length === 0 &&
        (securityRows.value ?? []).length === 0,
);
/** 问句面与分区通知面 403：按「无权 + 不泄露存在性」处理，不当作错误重试。 */
const questionsForbidden = computed(() => forbidden.value);
const securityForbidden = computed(() => securityNotices.forbidden.value);

/** 分区通知状态由 task-2070 读模型派生；403 归页面既有的 forbidden 块。 */
const securityNoticeState = securityNotices.kind;
const securityNoticeText = computed(() => t(SECURITY_NOTICE_TEXT_KEYS[securityNoticeState.value]));
const securityNoticeClass = computed(() => [
    "text-xs",
    securityNoticeState.value === "error" ? "text-destructive" : "text-muted-foreground",
]);

async function reloadQuestions(): Promise<void> {
    await questions.reload();
}

async function reloadAnnouncements(): Promise<void> {
    announcementLoading.value = true;
    announcementError.value = "";
    try {
        const rows = await request<AnnouncementRow[]>("/announcements?limit=50");
        announcementRows.value = Array.isArray(rows) ? rows : [];
    } catch (cause) {
        announcementRows.value = null;
        announcementError.value = cause instanceof Error ? cause.message : String(cause);
    } finally {
        announcementLoading.value = false;
    }
}

async function loadSubscriptions(): Promise<void> {
    try {
        subscriptions.value = await request<SubscriptionRow[]>("/announcements/subscriptions");
    } catch {
        subscriptions.value = [];
    }
}

async function changeSubscription(channel: AnnouncementChannel, event: Event): Promise<void> {
    const subscription = (event.target as HTMLSelectElement).value as AnnouncementSubscription;
    subscriptionBusy.value = channel;
    try {
        const updated = await request<SubscriptionRow>(
            `/announcements/subscriptions/${encodeURIComponent(channel)}`,
            {
                method: "PUT",
                body: JSON.stringify({ subscription }),
            },
        );
        subscriptions.value = subscriptions.value.map((row) =>
            row.channel === channel ? updated : row,
        );
    } catch {
        await loadSubscriptions();
    } finally {
        subscriptionBusy.value = "";
    }
}

function toggleAnnouncement(row: AnnouncementRow): void {
    const next = new Set(expandedAnnouncements.value);
    if (next.has(row.id)) {
        next.delete(row.id);
    } else {
        next.add(row.id);
        if (!row.read) void markAnnouncementRead(row);
    }
    expandedAnnouncements.value = next;
}

async function markAnnouncementRead(row: AnnouncementRow): Promise<void> {
    if (row.read) return;
    try {
        await request(`/announcements/${encodeURIComponent(row.id)}/read`, { method: "POST" });
        if (announcementRows.value) {
            for (const item of announcementRows.value) {
                if (item.id === row.id) item.read = true;
            }
        }
    } catch {
        // The read receipt is best-effort; the announcement itself stays readable.
    }
}

async function openAnnouncementComposer(): Promise<void> {
    showAnnouncementComposer.value = !showAnnouncementComposer.value;
    publishError.value = "";
    if (!showAnnouncementComposer.value) return;
    if (workspaceOptions.value.length === 0) {
        try {
            workspaceOptions.value = await request<WorkspaceOption[]>("/workspaces");
            if (!publishForm.value.workspaceId && workspaceOptions.value[0]) {
                publishForm.value.workspaceId = workspaceOptions.value[0].id;
            }
        } catch {
            workspaceOptions.value = [];
        }
    }
}

const decisionWorkspaceId = computed(
    () => publishForm.value.workspaceId || workspaceOptions.value[0]?.id || "",
);

async function loadWorkspaceOptions(): Promise<void> {
    if (workspaceOptions.value.length > 0) return;
    try {
        workspaceOptions.value = await request<WorkspaceOption[]>("/workspaces");
        if (!publishForm.value.workspaceId && workspaceOptions.value[0]) {
            publishForm.value.workspaceId = workspaceOptions.value[0].id;
        }
    } catch {
        workspaceOptions.value = [];
    }
}

function announcementPayload(): Record<string, unknown> {
    return {
        channel: publishForm.value.channel,
        title: publishForm.value.title.trim(),
        body: publishForm.value.body,
        visibility: publishForm.value.visibility,
        notify: publishForm.value.notify,
        mentions: [],
        refs: [],
    };
}

async function publishAnnouncement(): Promise<void> {
    publishError.value = "";
    if (!publishForm.value.title.trim() || !publishForm.value.body.trim()) {
        publishError.value = t("userQuestions.announcements.titleRequired");
        return;
    }
    const isInstance = publishForm.value.visibility === "instance";
    const workspaceId = publishForm.value.workspaceId;
    if (!isInstance && !workspaceId) {
        publishError.value = t("userQuestions.announcements.workspaceRequired");
        return;
    }
    publishBusy.value = true;
    try {
        if (isInstance) {
            await request("/announcements", {
                method: "POST",
                body: JSON.stringify(announcementPayload()),
            });
        } else {
            await request(`/workspaces/${encodeURIComponent(workspaceId)}/announcements`, {
                method: "POST",
                headers: workspaceHeaders(workspaceId),
                body: JSON.stringify(announcementPayload()),
            });
        }
        publishForm.value = {
            ...publishForm.value,
            title: "",
            body: "",
        };
        showAnnouncementComposer.value = false;
        await reloadAnnouncements();
    } catch (cause) {
        publishError.value = presentCauseError(
            t,
            cause,
            t("userQuestions.announcements.publishFailed"),
        ).copy;
    } finally {
        publishBusy.value = false;
    }
}

function channelLabel(channel: AnnouncementChannel): string {
    return t(CHANNEL_LABEL_KEYS[channel]);
}

function visibilityLabel(visibility: AnnouncementVisibility): string {
    return t(VISIBILITY_LABEL_KEYS[visibility]);
}

function notifyLabel(notify: AnnouncementNotify): string {
    return t(NOTIFY_LABEL_KEYS[notify]);
}

function subscriptionLabel(subscription: AnnouncementSubscription): string {
    return t(SUBSCRIPTION_LABEL_KEYS[subscription]);
}

function retry(): void {
    void reloadQuestions();
    void agent.refreshPendingApprovals(true);
    void reloadAnnouncements();
    void loadSubscriptions();
    void securityNotices.reload();
}

async function submit(question: UserQuestionView, text: string): Promise<void> {
    submittingId.value = question.id;
    const { [question.id]: _cleared, ...rest } = errorById.value;
    errorById.value = rest;
    try {
        await questions.answer(question.id, text);
    } catch (cause) {
        errorById.value = { ...errorById.value, [question.id]: t(questionErrorKey(cause)) };
    } finally {
        submittingId.value = null;
    }
}

/**
 * 解析某会话所属工作区后跳到会话页。
 *
 * 解析失败（会话已删 / 无权读）时不跳空页：给一条可读提示，留在本页。
 * 独立会话（`workspaceId = null`）走 `/chat/<sid>`，与既有独立会话路径同形。
 */
async function openSession(sessionId: string, runId?: string | null): Promise<void> {
    if (workspaceBySessionId.value[sessionId] === undefined) {
        resolvingSession.value = sessionId;
        try {
            const session = await sessionStore.loadSession(sessionId);
            workspaceBySessionId.value = {
                ...workspaceBySessionId.value,
                [sessionId]: session.workspaceId ?? null,
            };
        } catch {
            workspaceBySessionId.value = { ...workspaceBySessionId.value, [sessionId]: null };
        } finally {
            resolvingSession.value = null;
        }
    }
    const workspaceId = workspaceBySessionId.value[sessionId];
    if (runId) {
        const target = entityRoute({
            kind: "run",
            id: runId,
            sessionId,
            workspaceId,
        });
        if (target) {
            void router.push(target);
            return;
        }
    }
    void router.push(
        workspaceId ? workspaceSessionPath(workspaceId, sessionId) : standaloneChatPath(sessionId),
    );
}

/*
 * 本页是**顶层路由**（与 `/members` 同形，不挂 `AppLayout`），所以那一套 30s 轮询不会跟着来。
 * 这里只做**一次**首拉，把 `agentStore` 的投影填上；轮询本身仍归 `AppLayout`（回到工作区后由它接管），
 * 本页**不新起第二套定时器** —— 开一个 setInterval 会让「同一个 GET 两套节奏」成为新的双事实源。
 *
 * 用 `reload()` 而不是 `ensureLoaded()`：`ensureLoaded` 在 `items !== null && !error` 时直接返回，
 * 而工作区壳可能已经把投影填成 `[]`（用户从那个页面点进来时就是这样）—— 那样本页会显示
 * 「没有待办」而实际有待答。`reload()` 幂等（并发在途时只复用同一个 promise），代价是一次 GET。
 */
onMounted(() => {
    if (!loading.value) void questions.reload();
    if (pendingApprovalSummaries.value.length === 0 && !pendingApprovalsLoading.value) {
        void agent.refreshPendingApprovals(true);
    }
    void loadSubscriptions();
    void reloadAnnouncements();
    void loadWorkspaceOptions();
    void securityNotices.ensureLoaded();
});
</script>

<template>
    <main
        id="main-content"
        tabindex="-1"
        class="flex h-full min-h-0 flex-col gap-4 overflow-y-auto p-6"
        data-testid="notifications-page"
    >
        <header class="flex flex-col gap-1">
            <h1 class="text-lg font-semibold">{{ t("userQuestions.pageTitle") }}</h1>
            <p class="text-sm text-muted-foreground">{{ t("userQuestions.pageDesc") }}</p>
            <p class="text-xs text-muted-foreground" data-testid="notifications-zero-hint">
                {{ t("userQuestions.hintBanner") }}
            </p>
        </header>

        <div
            v-if="pageLoading"
            class="flex items-center gap-2 text-sm text-muted-foreground"
            data-testid="notifications-loading"
        >
            <LoaderCircle class="size-4" aria-hidden="true" />
            {{ t("userQuestions.loadingPage") }}
        </div>

        <div
            v-else-if="pageEmpty"
            class="flex flex-col items-start gap-2 rounded-md border border-border/60 bg-muted/20 p-4"
            data-testid="notifications-empty"
        >
            <p class="text-sm font-medium">{{ t("userQuestions.emptyTitle") }}</p>
            <p class="text-xs text-muted-foreground">{{ t("userQuestions.emptyDesc") }}</p>
        </div>

        <div class="flex flex-col gap-3" data-testid="notifications-announcements">
            <div class="flex flex-wrap items-start justify-between gap-2">
                <div class="min-w-0">
                    <h2 class="flex items-center gap-1.5 text-sm font-medium">
                        <Megaphone class="size-4 text-muted-foreground" aria-hidden="true" />
                        {{ t("userQuestions.announcements.title") }}
                    </h2>
                    <p class="mt-0.5 text-xs text-muted-foreground">
                        {{ t("userQuestions.announcements.description") }}
                    </p>
                </div>
                <div class="flex shrink-0 items-center gap-1.5">
                    <Button
                        variant="ghost"
                        size="sm"
                        data-testid="notifications-announcements-refresh"
                        @click="reloadAnnouncements"
                    >
                        <RefreshCw class="size-3.5" aria-hidden="true" />
                        {{ t("common.refresh") }}
                    </Button>
                    <Button
                        variant="outline"
                        size="sm"
                        data-testid="notifications-announcements-publish"
                        @click="openAnnouncementComposer"
                    >
                        <Plus class="size-3.5" aria-hidden="true" />
                        {{ t("userQuestions.announcements.publish") }}
                    </Button>
                </div>
            </div>

            <details
                v-if="subscriptions.length > 0"
                class="rounded-md border border-border/60 bg-muted/20 px-3 py-2"
                data-testid="notifications-announcements-subscriptions"
            >
                <summary class="cursor-pointer text-xs font-medium">
                    {{ t("userQuestions.announcements.subscriptions") }}
                </summary>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("userQuestions.announcements.subscriptionsHint") }}
                </p>
                <div class="mt-2 grid gap-2 sm:grid-cols-2">
                    <label
                        v-for="row in subscriptions"
                        :key="row.channel"
                        class="flex items-center justify-between gap-2 text-xs"
                    >
                        <span>{{ channelLabel(row.channel) }}</span>
                        <select
                            class="h-7 rounded-md border border-border bg-background px-2 text-xs"
                            :value="row.subscription"
                            :disabled="subscriptionBusy === row.channel"
                            :data-testid="`notifications-announcements-subscription-${row.channel}`"
                            @change="changeSubscription(row.channel, $event)"
                        >
                            <option
                                v-for="option in SUBSCRIPTION_OPTIONS"
                                :key="option"
                                :value="option"
                            >
                                {{ subscriptionLabel(option) }}
                            </option>
                        </select>
                    </label>
                </div>
            </details>

            <div
                v-if="showAnnouncementComposer"
                class="flex flex-col gap-2 rounded-md border border-border/60 bg-card p-3"
                data-testid="notifications-announcements-composer"
            >
                <div class="grid gap-2 sm:grid-cols-2">
                    <label class="flex flex-col gap-1 text-xs">
                        <span>{{ t("userQuestions.announcements.workspace") }}</span>
                        <select
                            v-model="publishForm.workspaceId"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                            :disabled="publishForm.visibility === 'instance'"
                        >
                            <option v-if="workspaceOptions.length === 0" value="">
                                {{ t("userQuestions.announcements.noWorkspace") }}
                            </option>
                            <option
                                v-for="workspace in workspaceOptions"
                                :key="workspace.id"
                                :value="workspace.id"
                            >
                                {{ workspace.name }}
                            </option>
                        </select>
                    </label>
                    <label class="flex flex-col gap-1 text-xs">
                        <span>{{ t("userQuestions.announcements.channel") }}</span>
                        <select
                            v-model="publishForm.channel"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                        >
                            <option
                                v-for="channel in CHANNEL_OPTIONS"
                                :key="channel"
                                :value="channel"
                            >
                                {{ channelLabel(channel) }}
                            </option>
                        </select>
                    </label>
                    <label class="flex flex-col gap-1 text-xs">
                        <span>{{ t("userQuestions.announcements.visibility") }}</span>
                        <select
                            v-model="publishForm.visibility"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                        >
                            <option
                                v-for="visibility in VISIBILITY_OPTIONS"
                                :key="visibility"
                                :value="visibility"
                            >
                                {{ visibilityLabel(visibility) }}
                            </option>
                        </select>
                    </label>
                    <label class="flex flex-col gap-1 text-xs">
                        <span>{{ t("userQuestions.announcements.notify") }}</span>
                        <select
                            v-model="publishForm.notify"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                        >
                            <option v-for="notify in NOTIFY_OPTIONS" :key="notify" :value="notify">
                                {{ notifyLabel(notify) }}
                            </option>
                        </select>
                    </label>
                </div>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ t("userQuestions.announcements.titleField") }}</span>
                    <input
                        v-model="publishForm.title"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        :placeholder="t('userQuestions.announcements.titlePlaceholder')"
                        maxlength="200"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ t("userQuestions.announcements.bodyField") }}</span>
                    <textarea
                        v-model="publishForm.body"
                        class="min-h-24 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                        :placeholder="t('userQuestions.announcements.bodyPlaceholder')"
                        maxlength="20000"
                    />
                </label>
                <p v-if="publishError" class="text-xs text-destructive" role="alert">
                    {{ publishError }}
                </p>
                <div class="flex justify-end gap-2">
                    <Button variant="ghost" size="sm" @click="showAnnouncementComposer = false">
                        {{ t("userQuestions.announcements.cancel") }}
                    </Button>
                    <Button size="sm" :disabled="publishBusy" @click="publishAnnouncement">
                        {{
                            publishBusy
                                ? t("userQuestions.announcements.publishing")
                                : t("userQuestions.announcements.publish")
                        }}
                    </Button>
                </div>
            </div>

            <div
                v-if="announcementLoading && announcementRows === null"
                class="flex items-center gap-2 text-xs text-muted-foreground"
                data-testid="notifications-announcements-loading"
            >
                <LoaderCircle class="size-3.5" aria-hidden="true" />
                {{ t("userQuestions.announcements.loading") }}
            </div>
            <div
                v-else-if="announcementError"
                class="flex items-center gap-2 text-xs text-destructive"
                role="alert"
                data-testid="notifications-announcements-error"
            >
                <span>{{ t("userQuestions.announcements.loadFailed") }}</span>
                <Button variant="outline" size="sm" @click="reloadAnnouncements">
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("userQuestions.announcements.retry") }}
                </Button>
            </div>
            <Empty
                v-else-if="visibleAnnouncements.length === 0"
                data-testid="notifications-announcements-empty"
            >
                <EmptyHeader>
                    <EmptyTitle>{{ t("userQuestions.announcements.emptyTitle") }}</EmptyTitle>
                    <EmptyDescription>{{
                        t("userQuestions.announcements.emptyDesc")
                    }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
            <div v-else class="flex flex-col gap-2">
                <NotificationAnnouncementRow
                    v-for="row in visibleAnnouncements"
                    :key="row.id"
                    :row="row"
                    :channel-label="channelLabel(row.channel)"
                    :visibility-label="visibilityLabel(row.visibility)"
                    :notify-label="notifyLabel(row.notify)"
                    :expanded="expandedAnnouncements.has(row.id)"
                    :highlighted="highlightedAnnouncementId === row.id"
                    @toggle="toggleAnnouncement(row)"
                />
            </div>
        </div>

        <DecisionGapAlert
            v-if="decisionWorkspaceId"
            :workspace-id="decisionWorkspaceId"
            data-testid="notifications-decision-gaps"
        />

        <div class="flex flex-col gap-3" data-testid="notifications-security-access">
            <h2 class="text-sm font-medium">
                {{ t("userQuestions.securityAccess.title") }}
                <span
                    v-if="securityUnreadCount > 0"
                    class="text-xs text-muted-foreground"
                    data-testid="notifications-security-access-unread"
                    >{{
                        t("userQuestions.securityAccess.unreadCount", {
                            count: securityUnreadCount,
                        })
                    }}</span
                >
            </h2>
            <p
                :class="securityNoticeClass"
                :role="securityNoticeState === 'error' ? 'alert' : undefined"
                :data-testid="`notifications-security-access-${securityNoticeState || 'status'}`"
            >
                {{ securityNoticeText }}
            </p>
            <div v-if="!securityNoticeState && securityRows" class="flex flex-col gap-2">
                <SecurityNoticeRow
                    v-for="notice in securityRows"
                    :key="notice.id"
                    :row="notice"
                    @read="securityNotices.markRead(notice.id)"
                />
                <Button
                    v-if="securityNotices.nextCursor.value"
                    variant="outline"
                    size="sm"
                    class="self-start"
                    :disabled="securityNotices.loadingMore.value"
                    data-testid="notifications-security-access-load-more"
                    @click="securityNotices.loadMore()"
                >
                    {{
                        securityNotices.loadingMore.value
                            ? t("userQuestions.securityAccess.loadingMore")
                            : t("userQuestions.securityAccess.loadMore")
                    }}
                </Button>
            </div>
        </div>

        <div
            v-if="questionsForbidden || securityForbidden"
            class="flex flex-col items-start gap-1 rounded-md border border-border/60 bg-muted/20 p-4"
            data-testid="notifications-forbidden"
        >
            <p class="text-sm font-medium">{{ t("userQuestions.noPermissionTitle") }}</p>
            <p class="text-xs text-muted-foreground">{{ t("userQuestions.noPermissionDesc") }}</p>
        </div>

        <div class="flex flex-col gap-3" data-testid="notifications-questions">
            <h2 class="text-sm font-medium">{{ t("userQuestions.sectionPending") }}</h2>
            <div
                v-if="loading && questionRows.length === 0 && !questionsForbidden"
                class="text-xs text-muted-foreground"
                data-testid="notifications-questions-loading"
            >
                {{ t("userQuestions.loading") }}
            </div>
            <div
                v-else-if="error && !questionsForbidden"
                class="flex items-center gap-2 text-xs text-destructive"
                role="alert"
                data-testid="notifications-questions-error"
            >
                <span>{{ t("userQuestions.loadFailed") }}</span>
                <Button
                    variant="outline"
                    size="sm"
                    data-testid="notifications-questions-retry"
                    @click="reloadQuestions"
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("userQuestions.retry") }}
                </Button>
            </div>
            <p
                v-else-if="questionRows.length === 0 && !questionsForbidden"
                class="text-xs text-muted-foreground"
                data-testid="notifications-questions-empty"
            >
                {{ t("userQuestions.empty") }}
            </p>
            <div v-else class="flex flex-col gap-2">
                <div
                    v-for="row in questionRows"
                    :key="row.id"
                    class="flex flex-col gap-2 rounded-md border border-border/60 p-2"
                >
                    <UserQuestionCard
                        :question="row"
                        :submitting="submittingId === row.id"
                        :error-text="errorById[row.id]"
                        @answer="submit(row, $event)"
                    />
                    <Button
                        variant="ghost"
                        size="sm"
                        class="self-start"
                        :disabled="resolvingSession === row.sessionId"
                        :data-testid="`notifications-go-answer-${row.id}`"
                        @click="openSession(row.sessionId, row.runId)"
                    >
                        <MessageCircleQuestion class="size-3.5" aria-hidden="true" />
                        {{ t("userQuestions.goAnswer") }}
                    </Button>
                </div>
            </div>
        </div>

        <div class="flex flex-col gap-3" data-testid="notifications-approvals">
            <h2 class="flex items-center gap-1.5 text-sm font-medium">
                <ShieldCheck class="size-4 text-muted-foreground" aria-hidden="true" />
                {{ t("userQuestions.sectionApprovals") }}
                <span
                    class="text-xs font-normal text-muted-foreground"
                    data-testid="notifications-approvals-total"
                >
                    {{ t("userQuestions.approvalsCount", { count: approvalTotal }) }}
                </span>
            </h2>
            <div
                v-if="pendingApprovalsLoading && approvalRows.length === 0"
                class="text-xs text-muted-foreground"
                data-testid="notifications-approvals-loading"
            >
                {{ t("userQuestions.approvalsLoading") }}
            </div>
            <div
                v-else-if="pendingApprovalsError"
                class="flex items-center gap-2 text-xs text-destructive"
                role="alert"
                data-testid="notifications-approvals-error"
            >
                <span>{{ t("userQuestions.approvalsFailed") }}</span>
                <Button
                    variant="outline"
                    size="sm"
                    data-testid="notifications-approvals-retry"
                    @click="retry"
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("userQuestions.retry") }}
                </Button>
            </div>
            <p
                v-else-if="approvalRows.length === 0"
                class="text-xs text-muted-foreground"
                data-testid="notifications-approvals-empty"
            >
                {{ t("userQuestions.approvalsEmpty") }}
            </p>
            <div v-else class="flex flex-col gap-2">
                <div
                    v-for="row in approvalRows"
                    :key="row.sessionId"
                    class="flex flex-wrap items-center gap-2 rounded-md border border-border/60 p-2 text-sm"
                    :data-testid="`notifications-approval-row-${row.sessionId}`"
                >
                    <span class="min-w-0 flex-1 truncate">{{
                        t("userQuestions.approvalsSession", { id: shortId(row.sessionId) })
                    }}</span>
                    <span class="text-xs tabular-nums text-muted-foreground">{{ row.count }}</span>
                    <span class="text-xs text-muted-foreground">
                        {{
                            t("userQuestions.approvalsOldest", {
                                time: formatDateTime(row.oldestRequestedAt),
                            })
                        }}
                    </span>
                    <Button
                        variant="outline"
                        size="sm"
                        :disabled="resolvingSession === row.sessionId"
                        :data-testid="`notifications-approvals-open-${row.sessionId}`"
                        @click="openSession(row.sessionId)"
                    >
                        {{ t("userQuestions.approvalsOpen") }}
                    </Button>
                </div>
            </div>
        </div>
    </main>
</template>
