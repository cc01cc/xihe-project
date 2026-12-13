<script setup lang="ts">
/**
 * 全局「消息」页。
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
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { useRoute, useRouter } from "vue-router";
import { Megaphone, Plus, RefreshCw, MessageCircleQuestion } from "@lucide/vue";
import { storeToRefs } from "pinia";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";
import { useAgentStore } from "../../../stores/agent";
import { useSessionStore } from "../../../stores/session";
import { presentCauseError } from "../../../lib/errorMessages";
import { validateField, type FormFieldRuleId } from "../../../lib/formValidation";
import { standaloneChatPath, workspaceSessionPath } from "../../../lib/routes";
import { entityRoute } from "../../../lib/entityRoutes";
import { readActiveWorkspaceId, tabWorkspaceRevisionRef } from "../../../lib/workspaceContext";
import { request, workspaceHeaders } from "../../../composables/api";
import { useFocusTarget } from "../../../composables/useFocusTarget";
import { Alert, AlertDescription } from "../../../components/ui/alert";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { Field, FieldLabel } from "../../../components/ui/field";
import LoadingSurface from "../../../components/LoadingSurface.vue";
import UserQuestionCard from "../../workspace/components/UserQuestionCard.vue";
import DecisionGapAlert from "../components/DecisionGapAlert.vue";
import NotificationApprovalsSection from "../components/NotificationApprovalsSection.vue";
import NotificationAnnouncementRow from "../components/NotificationAnnouncementRow.vue";
import SecurityNoticeRow from "../components/SecurityNoticeRow.vue";
import { SECURITY_NOTICE_TEXT_KEYS, useSecurityNotices } from "../useSecurityNotices";
import { questionErrorKey } from "../../workspace/composables/userQuestionError";
import type { UserQuestionView } from "../../../types/userQuestion";

const t = useT();
const runtimeT = useRuntimeT();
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
/** 提交过至少一次才显示必填红字；值非法则即时禁用发布。 */
const publishTried = ref(false);
/** 一个字段一条 computed；`touched` 统一跟 `publishTried` 走（本页只有发布这一个提交动作）。 */
const fieldCheck = (ruleId: FormFieldRuleId, read: () => string) =>
    computed(() => validateField(ruleId, read(), { touched: publishTried.value }));
const titleValidation = fieldCheck("text.required.medium", () => publishForm.value.title);
// 三个枚举 select 的取值恒来自固定选项表；`select.required` 只判「选了值」，与既有行为等价。
const channelValidation = fieldCheck("select.required", () => publishForm.value.channel);
const visibilityValidation = fieldCheck("select.required", () => publishForm.value.visibility);
const notifyValidation = fieldCheck("select.required", () => publishForm.value.notify);
/**
 * 工作区选择只在非 `instance` 可见性下必填（instance 公告不带 workspaceId）。
 * `validateField` 不做条件，因此「是否必填」在 `workspaceRequired` 里按可见性收口。
 */
const workspaceValidation = fieldCheck("select.required", () => publishForm.value.workspaceId);
const workspaceRequired = computed(
    () => publishForm.value.visibility !== "instance" && workspaceValidation.value.submitDisabled,
);
// 公告正文是必填多行文本域（`maxlength` 20 000，与后端上限一致）：走多行必填族，
// 只拦换行/制表之外的控制字符，长度按码点。
const bodyValidation = fieldCheck("textarea.required.20000", () => publishForm.value.body);
const publishSubmitDisabled = computed(
    () =>
        titleValidation.value.submitDisabled ||
        bodyValidation.value.submitDisabled ||
        workspaceRequired.value ||
        channelValidation.value.submitDisabled ||
        visibilityValidation.value.submitDisabled ||
        notifyValidation.value.submitDisabled,
);

const questionRows = computed(() => items.value ?? []);
const approvalRows = computed(() => pendingApprovalSummaries.value);
const workspaceRevision = tabWorkspaceRevisionRef();
/**
 * `/approvals/pending` 是**工作区作用域**读面（无 `X-Workspace-Id` 时 CP 回
 * `409 WORKSPACE_CONTEXT_REQUIRED`），而本页是工作区无关的全局页。
 *
 * <p>没有工作区上下文时不能发这条请求：全局 409 处理器会把页面弹回 `/workbench`，
 * 表现为「点消息又跳回工作台」。本页只在有上下文时读取审批投影；没有时显式降级为空态，
 * 不隐藏入口、不把 409 当权限错误重试。</p>
 */
const approvalsAvailable = computed(() => {
    void workspaceRevision.value;
    return readActiveWorkspaceId() !== null;
});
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
        approvalsAvailable.value &&
        questionRows.value.length === 0 &&
        approvalRows.value.length === 0 &&
        (securityRows.value ?? []).length === 0,
);
/** 问句面与分区通知面 403：按「无权 + 不泄露存在性」处理，不当作错误重试。 */
const questionsForbidden = computed(() => forbidden.value);
const securityForbidden = computed(() => securityNotices.forbidden.value);

/** 分区通知状态由读模型派生；403 归页面既有的 forbidden 块。 */
const securityNoticeText = computed(() => t(SECURITY_NOTICE_TEXT_KEYS[securityNotices.kind.value]));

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
    publishTried.value = true;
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
    if (publishSubmitDisabled.value) return;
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
            widenTranslate(t),
            cause,
            t("userQuestions.announcements.publishFailed"),
        ).copy;
    } finally {
        publishBusy.value = false;
    }
}

function channelLabel(channel: AnnouncementChannel): string {
    return runtimeT(CHANNEL_LABEL_KEYS[channel]);
}

function visibilityLabel(visibility: AnnouncementVisibility): string {
    return runtimeT(VISIBILITY_LABEL_KEYS[visibility]);
}

function notifyLabel(notify: AnnouncementNotify): string {
    return runtimeT(NOTIFY_LABEL_KEYS[notify]);
}

function subscriptionLabel(subscription: AnnouncementSubscription): string {
    return runtimeT(SUBSCRIPTION_LABEL_KEYS[subscription]);
}

function retry(): void {
    void reloadQuestions();
    if (approvalsAvailable.value) void agent.refreshPendingApprovals(true);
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
        errorById.value = { ...errorById.value, [question.id]: runtimeT(questionErrorKey(cause)) };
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
    if (
        approvalsAvailable.value &&
        pendingApprovalSummaries.value.length === 0 &&
        !pendingApprovalsLoading.value
    ) {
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

        <LoadingSurface
            v-if="pageLoading"
            compact
            :rows="2"
            :label="t('userQuestions.loadingPage')"
            testid="notifications-loading"
        />

        <Empty
            v-else-if="pageEmpty"
            class="items-start rounded-md border-border/60 bg-muted/20 p-4 text-left"
            data-testid="notifications-empty"
        >
            <EmptyTitle>{{ t("userQuestions.emptyTitle") }}</EmptyTitle>
            <EmptyDescription class="text-xs">{{ t("userQuestions.emptyDesc") }}</EmptyDescription>
        </Empty>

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
                    <Field
                        v-for="row in subscriptions"
                        :key="row.channel"
                        orientation="horizontal"
                        class="justify-between gap-2 text-xs"
                    >
                        <FieldLabel
                            class="text-xs font-normal"
                            :for="`notifications-announcements-subscription-${row.channel}`"
                        >
                            {{ channelLabel(row.channel) }}
                        </FieldLabel>
                        <select
                            :id="`notifications-announcements-subscription-${row.channel}`"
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
                    </Field>
                </div>
            </details>

            <div
                v-if="showAnnouncementComposer"
                class="flex flex-col gap-2 rounded-md border border-border/60 bg-card p-3"
                data-testid="notifications-announcements-composer"
            >
                <div class="grid gap-2 sm:grid-cols-2">
                    <Field class="gap-1 text-xs">
                        <FieldLabel for="announcement-workspace" class="text-xs">
                            {{ t("userQuestions.announcements.workspace") }}
                        </FieldLabel>
                        <select
                            id="announcement-workspace"
                            v-model="publishForm.workspaceId"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                            :disabled="publishForm.visibility === 'instance'"
                            data-form-field="select.required"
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
                        <p
                            v-if="workspaceRequired && workspaceValidation.showError"
                            class="text-xs text-destructive"
                        >
                            {{ t(workspaceValidation.primaryIssue!.messageKey) }}
                        </p>
                    </Field>
                    <Field class="gap-1 text-xs">
                        <FieldLabel for="announcement-channel" class="text-xs">
                            {{ t("userQuestions.announcements.channel") }}
                        </FieldLabel>
                        <select
                            id="announcement-channel"
                            v-model="publishForm.channel"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                            data-form-field="select.required"
                        >
                            <option
                                v-for="channel in CHANNEL_OPTIONS"
                                :key="channel"
                                :value="channel"
                            >
                                {{ channelLabel(channel) }}
                            </option>
                        </select>
                        <p v-if="channelValidation.showError" class="text-xs text-destructive">
                            {{ t(channelValidation.primaryIssue!.messageKey) }}
                        </p>
                    </Field>
                    <Field class="gap-1 text-xs">
                        <FieldLabel for="announcement-visibility" class="text-xs">
                            {{ t("userQuestions.announcements.visibility") }}
                        </FieldLabel>
                        <select
                            id="announcement-visibility"
                            v-model="publishForm.visibility"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                            data-form-field="select.required"
                        >
                            <option
                                v-for="visibility in VISIBILITY_OPTIONS"
                                :key="visibility"
                                :value="visibility"
                            >
                                {{ visibilityLabel(visibility) }}
                            </option>
                        </select>
                        <p v-if="visibilityValidation.showError" class="text-xs text-destructive">
                            {{ t(visibilityValidation.primaryIssue!.messageKey) }}
                        </p>
                    </Field>
                    <Field class="gap-1 text-xs">
                        <FieldLabel for="announcement-notify" class="text-xs">
                            {{ t("userQuestions.announcements.notify") }}
                        </FieldLabel>
                        <select
                            id="announcement-notify"
                            v-model="publishForm.notify"
                            class="h-8 rounded-md border border-border bg-background px-2 text-xs"
                            data-form-field="select.required"
                        >
                            <option v-for="notify in NOTIFY_OPTIONS" :key="notify" :value="notify">
                                {{ notifyLabel(notify) }}
                            </option>
                        </select>
                        <p v-if="notifyValidation.showError" class="text-xs text-destructive">
                            {{ t(notifyValidation.primaryIssue!.messageKey) }}
                        </p>
                    </Field>
                </div>
                <Field class="gap-1 text-xs">
                    <FieldLabel for="announcement-title" class="text-xs">
                        {{ t("userQuestions.announcements.titleField") }}
                    </FieldLabel>
                    <input
                        id="announcement-title"
                        v-model="publishForm.title"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        :placeholder="t('userQuestions.announcements.titlePlaceholder')"
                        maxlength="200"
                        data-form-field="text.required.medium"
                    />
                    <p v-if="titleValidation.showError" class="text-xs text-destructive">
                        {{ t(titleValidation.primaryIssue!.messageKey) }}
                    </p>
                </Field>
                <Field class="gap-1 text-xs">
                    <FieldLabel for="announcement-body" class="text-xs">
                        {{ t("userQuestions.announcements.bodyField") }}
                    </FieldLabel>
                    <textarea
                        id="announcement-body"
                        v-model="publishForm.body"
                        class="min-h-24 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                        :placeholder="t('userQuestions.announcements.bodyPlaceholder')"
                        maxlength="20000"
                        data-form-field="textarea.required.20000"
                    />
                    <p v-if="bodyValidation.showError" class="text-xs text-destructive">
                        {{ t(bodyValidation.primaryIssue!.messageKey) }}
                    </p>
                </Field>
                <Alert v-if="publishError" variant="destructive" class="text-xs">
                    <AlertDescription>{{ publishError }}</AlertDescription>
                </Alert>
                <div class="flex justify-end gap-2">
                    <Button variant="ghost" size="sm" @click="showAnnouncementComposer = false">
                        {{ t("userQuestions.announcements.cancel") }}
                    </Button>
                    <Button
                        size="sm"
                        :disabled="publishBusy || publishSubmitDisabled"
                        @click="publishAnnouncement"
                    >
                        {{
                            publishBusy
                                ? t("userQuestions.announcements.publishing")
                                : t("userQuestions.announcements.publish")
                        }}
                    </Button>
                </div>
            </div>

            <LoadingSurface
                v-if="announcementLoading && announcementRows === null"
                compact
                :rows="1"
                :label="t('userQuestions.announcements.loading')"
                testid="notifications-announcements-loading"
            />
            <div
                v-else-if="announcementError"
                class="flex items-center gap-2 text-xs"
                data-testid="notifications-announcements-error"
            >
                <Alert variant="destructive" class="flex-1">
                    <AlertDescription>{{
                        t("userQuestions.announcements.loadFailed")
                    }}</AlertDescription>
                </Alert>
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
            <LoadingSurface
                v-if="securityNotices.kind.value === 'loading'"
                compact
                :rows="1"
                :label="securityNoticeText"
                testid="notifications-security-access-loading"
            />
            <Alert
                v-else-if="securityNotices.kind.value === 'error'"
                variant="destructive"
                data-testid="notifications-security-access-error"
            >
                <AlertDescription>{{ securityNoticeText }}</AlertDescription>
            </Alert>
            <Empty
                v-else-if="securityNotices.kind.value === 'empty'"
                class="border-0 p-2"
                data-testid="notifications-security-access-empty"
            >
                <EmptyTitle class="text-xs">{{ securityNoticeText }}</EmptyTitle>
            </Empty>
            <p
                v-else
                class="text-xs text-muted-foreground"
                data-testid="notifications-security-access-status"
            >
                {{ securityNoticeText }}
            </p>
            <div v-if="!securityNotices.kind.value && securityRows" class="flex flex-col gap-2">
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
            <LoadingSurface
                v-if="loading && questionRows.length === 0 && !questionsForbidden"
                compact
                :rows="1"
                :label="t('userQuestions.loading')"
                testid="notifications-questions-loading"
            />
            <div
                v-else-if="error && !questionsForbidden"
                class="flex items-center gap-2 text-xs"
                data-testid="notifications-questions-error"
            >
                <Alert variant="destructive" class="flex-1">
                    <AlertDescription>{{ t("userQuestions.loadFailed") }}</AlertDescription>
                </Alert>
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
            <Empty
                v-else-if="questionRows.length === 0 && !questionsForbidden"
                class="border-0 p-2"
                data-testid="notifications-questions-empty"
            >
                <EmptyTitle class="text-xs">{{ t("userQuestions.empty") }}</EmptyTitle>
            </Empty>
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

        <NotificationApprovalsSection
            :available="approvalsAvailable"
            :rows="approvalRows"
            :loading="pendingApprovalsLoading"
            :error="pendingApprovalsError"
            :resolving-session="resolvingSession"
            @retry="retry"
            @open="openSession"
        />
    </main>
</template>
