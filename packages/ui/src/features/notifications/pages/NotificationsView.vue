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
 * 点击一条 = 落到**会话**（`/workspace/<ws>/session/<sid>`）。
 * 「滚到那条提醒」的目标页今天没有消费能力（会话页只认 `?agent=` / `?sessionConfig=`），
 * 按卡面要求**不另造跨页协议**，只跳会话；A3/滚动定位进 backlog。
 */
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { LoaderCircle, RefreshCw, MessageCircleQuestion, ShieldCheck } from "@lucide/vue";
import { storeToRefs } from "pinia";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";
import { useAgentStore } from "../../../stores/agent";
import { useSessionStore } from "../../../stores/session";
import { formatDateTime } from "../../../lib/dateFormat";
import { shortId } from "../../../lib/shortId";
import { standaloneChatPath, workspaceSessionPath } from "../../../lib/routes";
import { Button } from "../../../components/ui/button";
import UserQuestionCard from "../../workspace/components/UserQuestionCard.vue";
import { questionErrorKey } from "../../workspace/composables/userQuestionError";
import type { UserQuestionView } from "../../../types/userQuestion";

const { t } = useI18n();
const router = useRouter();

const questions = useUserQuestionsStore();
const agent = useAgentStore();
const sessionStore = useSessionStore();
const { items, loading, error, forbidden } = storeToRefs(questions);
const { pendingApprovalSummaries, pendingApprovalsLoading, pendingApprovalsError } =
    storeToRefs(agent);

const submittingId = ref<string | null>(null);
const errorById = ref<Record<string, string>>({});
/** 会话 → workspaceId 的解析缓存（`UserQuestionView` 不带 workspaceId，需再读一次会话）。 */
const workspaceBySessionId = ref<Record<string, string | null>>({});
const resolvingSession = ref<string | null>(null);

const questionRows = computed(() => items.value ?? []);
const approvalRows = computed(() => pendingApprovalSummaries.value);
const approvalTotal = computed(() =>
    approvalRows.value.reduce((total, row) => total + row.count, 0),
);

/** 两路都「还没加载」才算 loading；任何一路有数据就按已有数据渲染。 */
const pageLoading = computed(
    () =>
        (loading.value && items.value === null) ||
        (pendingApprovalsLoading.value && approvalRows.value.length === 0),
);
/** 一条都没有、且两路都成功读完 ⇒ 真空（与「还没加载」区分开）。 */
const pageEmpty = computed(
    () =>
        !pageLoading.value &&
        !error.value &&
        !pendingApprovalsError.value &&
        questionRows.value.length === 0 &&
        approvalRows.value.length === 0,
);
/** 问句面 403：按「无权 + 不泄露存在性」处理，不当作错误重试。 */
const questionsForbidden = computed(() => forbidden.value);

async function reloadQuestions(): Promise<void> {
    await questions.reload();
}

function retry(): void {
    void reloadQuestions();
    void agent.refreshPendingApprovals(true);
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
async function openSession(sessionId: string): Promise<void> {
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
});
</script>

<template>
    <section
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
            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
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

        <div
            v-if="questionsForbidden"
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
                        @click="openSession(row.sessionId)"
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
    </section>
</template>
