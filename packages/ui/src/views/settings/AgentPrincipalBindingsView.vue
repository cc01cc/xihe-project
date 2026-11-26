<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute } from "vue-router";
import AgentDelegatedSessionsTable from "../../components/settings/AgentDelegatedSessionsTable.vue";
import AgentPrincipalSessionsTable from "../../components/settings/AgentPrincipalSessionsTable.vue";
import AgentWorkspaceBindingsPanel from "../../components/settings/AgentWorkspaceBindingsPanel.vue";
import { useSettingsTrail } from "../../components/settings/settingsTrail";
import { api } from "../../composables/api";
import { listInstanceAgents } from "../../services/instanceResources";
// task-92（缺口二）：绑定面板的勾选草稿是整页草稿，离开本页要确认；复用域页/组页/角色页同一套 composable。
import { useDraftLeaveGuard } from "../../composables/useDraftLeaveGuard";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../../components/ui/alert-dialog";
import { Button } from "../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../components/ui/select";

/**
 * task-153 S1：一个 agent 主体的**工作区绑定**整页（Lead C1=B）。
 *
 * <p>为什么是整页（不塞抽屉第 7 组）：`check-form-contract.mjs` 的 F4 判据
 * （DEV-011 §17.8）是抽屉顶级 section ≤6，而详情抽屉正好 6 组；绑定面本身是
 * 「工作区多选 × 每项 cap/角色」+ 委派会话表两处数据密集面。</p>
 *
 * <p>**主体名回落（§H8 / 卡面 H11，Lead 04:08 裁定）**：本页拿
 * `listAgentPrincipals()` 做**精确 id 匹配**取真名；取不到就显示 principalId +
 * 标注「暂未提供名称」（文案键 `agentBindings.nameUnavailable`）——**不写**
 * 「不存在 / 加载失败 / 无权限」（三者都不能从「名字没匹配上」推出来），
 * **不做**前缀模糊匹配，也**不从路由 query 传名**（深链与刷新都要成立）。</p>
 *
 * <p>补注（task-1057 复算）：早先这段写着「`api.ts` 没有单条读面」，该说法已过期 ——
 * `agentPrincipalApi.getAgentPrincipal()`（CP `GET /api/v1/agent-principals/{principalId}`，
 * task-195 落地）现在就在 `src/composables/api/agentPrincipal.ts` 里。
 * 也就是说「走列表精确匹配」当初是被读面缺失逼出来的，这个前提今天已不成立；
 * 但改不改走单条读面属业务卡的取舍（本页没有支撑该改动的实测数据），
 * **本卡只清注释、不改逻辑**。</p>
 */
const props = defineProps<{ id: string }>();

const route = useRoute();
const { t } = useI18n();

/** 路由参数优先；`props.id` 由路由 `props: true` 传入（两条都成立，防将来改壳漏接）。 */
const principalId = computed(() => props.id || String(route.params.id ?? ""));

/** 已绑工作区（绑定面板上报）——委派子会话表只查这些工作区。 */
const boundWorkspaces = ref<Array<{ workspaceId: string; workspaceName: string }>>([]);

/** 参与会话表的当前工作区：从已绑工作区里选，默认第一个。 */
const sessionsWorkspaceId = ref("");

function onBoundWorkspaces(rows: Array<{ workspaceId: string; workspaceName: string }>): void {
    boundWorkspaces.value = rows;
}

watch(
    () => boundWorkspaces.value.map((row) => row.workspaceId).join(","),
    () => {
        if (!boundWorkspaces.value.some((row) => row.workspaceId === sessionsWorkspaceId.value)) {
            sessionsWorkspaceId.value = boundWorkspaces.value[0]?.workspaceId ?? "";
        }
    },
    { immediate: true },
);

function onSessionsWorkspaceChange(value: unknown): void {
    sessionsWorkspaceId.value = typeof value === "string" ? value : "";
}

/**
 * task-92（缺口二）：页面层只做「脏没脏 → 点名」的翻译，不自己推断草稿（与 `SettingsDomainView`、
 * `RolesView` 同一分工）。点名用主体名 —— 用户在这一页看的标题就是它。
 */
const {
    draftLabels,
    promptOpen: leavePromptOpen,
    setDrafts,
    keepEditing,
    discardDrafts,
} = useDraftLeaveGuard();

function onBindingsDirty(dirty: boolean): void {
    setDrafts(dirty ? [displayName.value] : []);
}

const resolvedName = ref<string | null>(null);
const nameUnavailable = computed(() => resolvedName.value === null);

const displayName = computed(() => resolvedName.value ?? principalId.value);

/**
 * task-1168（裁定 a，D-1540 ①）：实例层主体**不参与工作区绑定**。
 *
 * <p>判定不能走用户前缀单条读面：`GET /agent-principals/{id}` 对 INSTANCE 行按既定语义一律
 * 404（`AgentPrincipalService.java:1081-1084`），拿不到 ownership。反过来，
 * `GET /instance/agent-principals`（`listInstancePrincipals()`，`AgentPrincipalService.java:1116-1121`）
 * 只回 `isInstanceOwned()` 行 ⇒ 命中 id 就是**正证据**。</p>
 *
 * <p>命中后本页只读：不挂写面板、不挂委派会话表。这样「手输深链就能绑实例主体」的隐藏能力消失，
 * 而不是靠调用方自觉。</p>
 */
const instanceOwned = ref(false);

/**
 * 面包屑四段（卡面 H7 ③）：设置 / 智能体主体（→ 实例级列表页） / {主体名} / 绑定。
 *
 * <p>第二段的链接是**同层向上**的 `/settings/instance/agent-principals`，不跨到
 * `/members`（那是工作区成员面，不是设置层页面）。</p>
 */
useSettingsTrail(() => [
    { label: t("agentBindings.crumbSubjects"), to: "/settings/instance/agent-principals" },
    { label: displayName.value },
    { label: t("agentBindings.crumbBindings") },
]);

onMounted(async () => {
    try {
        const principals = await api.listAgentPrincipals();
        const match = principals.find((item) => item.principalId === principalId.value);
        resolvedName.value = match?.name?.trim() ? match.name.trim() : null;
    } catch {
        // 读面失败 = 名字仍然拿不到；按卡面 H11 的默认回落（principalId），不额外解释成因。
        resolvedName.value = null;
    }
    try {
        const { agents } = await listInstanceAgents();
        instanceOwned.value = agents.some((row) => row.id === principalId.value);
    } catch {
        // 实例列表读取失败 ≠ 主体不是实例层：保持 false（不把「读不到」写成「不是」），
        // 既有用户层写面行为不变。
        instanceOwned.value = false;
    }
});
</script>

<template>
    <section class="min-h-full" data-testid="settings-agent-principal-bindings">
        <header class="border-b">
            <div class="mx-auto w-full max-w-6xl px-6 pt-4 pb-3">
                <div class="flex flex-wrap items-center gap-2">
                    <h2
                        data-testid="agent-bindings-subject-name"
                        class="text-xl leading-tight font-semibold tracking-tight break-all"
                    >
                        {{ displayName }}
                    </h2>
                    <span
                        v-if="nameUnavailable"
                        class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                        data-testid="agent-bindings-name-unavailable"
                        >{{ t("agentBindings.nameUnavailable") }}</span
                    >
                </div>
                <p class="mt-1 text-xs text-muted-foreground break-all">
                    {{ t("agentBindings.subjectIdLabel") }}
                    <code class="select-all font-mono text-[11px]">{{ principalId }}</code>
                </p>
            </div>
        </header>

        <!-- task-1168（裁定 a）：实例层主体只读说明，不挂写面。 -->
        <div
            v-if="instanceOwned"
            class="mx-auto w-full max-w-6xl px-6 py-4"
            data-testid="agent-bindings-instance-readonly"
        >
            <div class="rounded-md border border-border bg-muted/40 px-4 py-3">
                <h3 class="text-sm font-medium">{{ t("agentBindings.instanceReadonlyTitle") }}</h3>
                <p class="mt-1 text-xs leading-5 text-muted-foreground">
                    {{ t("agentBindings.instanceReadonlyBody", { name: displayName }) }}
                </p>
                <!-- 返回路径由设置区面包屑给出（第二段就是 /settings/instance/agent-principals），
                     本块不再造第二个同动作入口。 -->
            </div>
        </div>

        <div v-else class="mx-auto flex w-full max-w-6xl flex-col gap-8 px-6 py-4">
            <AgentWorkspaceBindingsPanel
                :principal-id="principalId"
                @bound-workspaces="onBoundWorkspaces"
                @dirty="onBindingsDirty"
            />
            <!-- S3-a：委派子会话读面（spawn-sessions count 为准；数据源只认这个端点）。 -->
            <AgentDelegatedSessionsTable
                :principal-id="principalId"
                :workspaces="boundWorkspaces"
            />
            <section
                class="flex min-h-0 flex-col gap-3"
                data-testid="agent-bindings-principal-sessions"
            >
                <div class="flex flex-wrap items-start justify-between gap-3">
                    <div>
                        <h2 class="text-base font-semibold">
                            {{ t("agentBindings.principalSessionsTitle") }}
                        </h2>
                        <p class="mt-1 text-sm text-muted-foreground">
                            {{ t("agentBindings.principalSessionsDesc") }}
                        </p>
                    </div>
                    <Select
                        v-if="boundWorkspaces.length"
                        :model-value="sessionsWorkspaceId"
                        @update:model-value="onSessionsWorkspaceChange"
                    >
                        <SelectTrigger
                            class="w-56"
                            :aria-label="t('agentBindings.sessionsWorkspace')"
                            data-testid="agent-bindings-principal-sessions-workspace-trigger"
                        >
                            <SelectValue :placeholder="t('agentBindings.sessionsWorkspace')" />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="row in boundWorkspaces"
                                :key="row.workspaceId"
                                :value="row.workspaceId"
                            >
                                {{ row.workspaceName }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                </div>
                <AgentPrincipalSessionsTable
                    :principal-id="principalId"
                    :workspace-id="sessionsWorkspaceId"
                />
            </section>
        </div>

        <!-- task-92：整页勾选草稿的离开确认（与域页/组页/角色页同 testid 同一动作）。 -->
        <AlertDialog
            :open="leavePromptOpen"
            @update:open="(value: boolean) => !value && keepEditing()"
        >
            <AlertDialogContent data-testid="settings-leave-confirm">
                <AlertDialogHeader>
                    <AlertDialogTitle>{{ t("settings.ia.leaveDraftTitle") }}</AlertDialogTitle>
                    <AlertDialogDescription>
                        {{
                            t("settings.ia.leaveDraftDesc", {
                                domains: draftLabels.join(" / "),
                            })
                        }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <AlertDialogFooter>
                    <AlertDialogCancel data-testid="settings-leave-keep" @click="keepEditing">
                        {{ t("settings.ia.leaveDraftKeep") }}
                    </AlertDialogCancel>
                    <Button
                        type="button"
                        variant="destructive"
                        data-testid="settings-leave-discard"
                        @click="discardDrafts"
                    >
                        {{ t("settings.ia.leaveDraftDiscard") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>
