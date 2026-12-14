<script setup lang="ts">
import { computed, ref } from "vue";
import { useT } from "@/i18n/useT";
import { CircleAlert, MoreHorizontal } from "@lucide/vue";
import { useRouter } from "vue-router";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuTrigger,
} from "../../../../components/ui/dropdown-menu";
import { standaloneChatPath, workspaceSessionPath } from "../../../../lib/routes";
import type { Session } from "../../../../types";
import type { DelegationUsageView } from "../../../../composables/api";
import { sessionDisplayTitle } from "../../lib/sessionTitle";

const props = withDefaults(
    defineProps<{
        session: Session;
        isActive: boolean;
        pendingCount?: number;
        forkBusy?: boolean;
        /** A delegated child session (badge + budget chip). */
        delegated?: boolean;
        /** Read-only budget chip; null until the usage view for this session resolves. */
        delegationUsage?: DelegationUsageView | null;
        /** Rendered indented under its parent row. */
        indent?: boolean;
        /** Top-level row in a workspace session group. */
        grouped?: boolean;
        /**
         * 其它工作区分组里的会话只能「点进去」，不能就地改名/分叉/删除 ——
         * 这些写入走的是 `X-Workspace-Id` 里的 tab 上下文，就地改会打到当前工作区。
         */
        canMutate?: boolean;
    }>(),
    {
        pendingCount: 0,
        forkBusy: false,
        delegated: false,
        delegationUsage: null,
        indent: false,
        grouped: false,
        canMutate: true,
    },
);

const emit = defineEmits<{
    select: [id: string];
    rename: [id: string, title: string];
    delete: [id: string];
    fork: [id: string];
}>();

const t = useT();
const router = useRouter();
const displayTitle = computed(() =>
    sessionDisplayTitle(props.session.title, t("workspace.sessionDefaultTitle")),
);

/**
 * 会话行 ⋯ 的「会话设置」= 打开这条会话的会话配置页签。
 *
 * <p>落点只有一处：工作区会话先路由到自身，并在 query 上带 `sessionConfig=<sid>`；
 * `WorkspaceWorkbench` 消费该 query 后调用 `openSessionConfigTab`（`openDockTab` 的
 * `tabs.includes` 就是「已有则聚焦、没有才新开」的唯一判定），随后抹掉 query。
 * 侧栏不自己开页签，也不另造 Sheet/面板组件。</p>
 *
 * <p>独立会话没有 dock，`ChatPanel` 里的 `SessionSettingsPanel` 摘要行就是它的就地配置入口
 * ⇒ 只路由到会话自身，不带 query（StandaloneChatView 没有 query 消费者）。</p>
 */
const isStandalone = computed(() => !props.session.workspaceId);
const canOpenActions = computed(() => props.canMutate || isStandalone.value);

async function openSessionSettings() {
    showContextMenu.value = false;
    const workspaceId = props.session.workspaceId;
    if (!workspaceId) {
        const target = standaloneChatPath(props.session.id);
        if (router.currentRoute.value.path !== target) await router.push(target);
        return;
    }
    const target = workspaceSessionPath(workspaceId, props.session.id);
    const sameSession = router.currentRoute.value.path === target;
    await router.push({
        path: target,
        query: {
            ...(sameSession ? router.currentRoute.value.query : {}),
            sessionConfig: props.session.id,
        },
    });
}

const isRenaming = ref(false);
const renameValue = ref("");
const showContextMenu = ref(false);
const contextMenuPosition = ref({ x: 0, y: 0 });

function handleClick() {
    emit("select", props.session.id);
}

function handleKeydown(event: KeyboardEvent) {
    if (isRenaming.value) return;
    if (event.key === "Enter" || event.key === " ") {
        event.preventDefault();
        handleClick();
    }
}

function handleContextMenu(e: MouseEvent) {
    e.preventDefault();
    contextMenuPosition.value = { x: e.clientX, y: e.clientY };
    showContextMenu.value = true;
}

function startRename() {
    renameValue.value = displayTitle.value;
    isRenaming.value = true;
    showContextMenu.value = false;
}

function confirmRename() {
    if (renameValue.value.trim()) {
        emit("rename", props.session.id, renameValue.value.trim());
    }
    isRenaming.value = false;
}

function handleDelete() {
    showContextMenu.value = false;
    emit("delete", props.session.id);
}

function handleFork() {
    showContextMenu.value = false;
    emit("fork", props.session.id);
}

function handleRenameKeydown(e: KeyboardEvent) {
    if (e.key === "Enter") confirmRename();
    if (e.key === "Escape") isRenaming.value = false;
}
</script>

<template>
    <div
        data-testid="session-item"
        class="group relative flex items-center gap-2 px-3 py-0.5 rounded-lg cursor-pointer transition-colors"
        :class="[
            isActive
                ? 'bg-selected-bg text-selected-fg'
                : 'hover:bg-accent/50 text-sidebar-foreground',
        ]"
        :data-active="isActive ? 'true' : undefined"
        :style="indent ? { paddingLeft: '2rem' } : grouped ? { paddingLeft: '1rem' } : undefined"
        :aria-current="isActive ? 'page' : undefined"
        @click="handleClick"
        @keydown="handleKeydown"
        @contextmenu="canOpenActions && handleContextMenu($event)"
    >
        <span
            v-if="isActive"
            aria-hidden="true"
            data-selected-indicator
            class="pointer-events-none absolute inset-y-1 start-1 w-0.5 rounded-full bg-selected-indicator"
        />
        <div v-if="isRenaming" class="flex-1 min-w-0">
            <input
                v-model="renameValue"
                class="w-full px-2 py-0.5 text-sm rounded border bg-background"
                autofocus
                @blur="confirmRename"
                @keydown.stop="handleRenameKeydown"
                @click.stop
            />
        </div>
        <!--
            标题区是**唯一的可交互元素**（原生 button）：role=button 的行容器会把行内 ⋯ 与
            重命名输入框一起吞进去，触发 axe `nested-interactive`
            （a11y-axe 基线 01-session-list 已按此写法清零，task-4）。
            空白处点击仍由外层 @click 兜住；键盘/空格由原生 button 语义承担。
        -->
        <button
            v-else
            type="button"
            class="flex min-w-0 flex-1 cursor-pointer flex-col items-start rounded-md text-start"
            :aria-label="displayTitle"
            @click.stop="handleClick"
        >
            <span class="flex items-center gap-1.5 min-w-0">
                <span data-testid="session-item-title" class="truncate text-sm">{{
                    displayTitle
                }}</span>
                <span
                    v-if="delegated"
                    data-testid="session-delegated-badge"
                    class="shrink-0 rounded border px-1 py-px text-xs leading-none text-muted-foreground"
                >
                    {{ t("chat.delegation.badge") }}
                </span>
            </span>
            <span
                v-if="delegated && delegationUsage"
                data-testid="session-delegation-chip"
                class="mt-0.5 block truncate text-xs leading-snug text-muted-foreground"
            >
                {{ t("chat.delegation.delegatedTo") }}
                {{ delegationUsage.principalName ?? "—" }} ｜ {{ t("chat.delegation.budgetUsage") }}
                {{ delegationUsage.usedSessions }}/{{ delegationUsage.maxCount }} ｜
                {{ t("chat.delegation.budgetDepth") }} {{ delegationUsage.currentDepth }}/{{
                    delegationUsage.maxDepth
                }}
            </span>
        </button>
        <!--
            次级动作入口（⋯）静息隐藏，hover 或 focus 时显示；触摸设备没有 hover，
            由媒体查询保留常显。键盘仍可 Tab 到原生 button，聚焦即显；右键菜单继续作为等价入口。
        -->
        <DropdownMenu v-if="canOpenActions">
            <DropdownMenuTrigger as-child>
                <button
                    type="button"
                    data-testid="session-item-more"
                    class="flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-muted-foreground opacity-0 transition-colors group-hover:opacity-100 group-focus-within:opacity-100 hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:opacity-100 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring [@media(hover:none)]:opacity-100"
                    :aria-label="t('sidebar.moreActions')"
                    :title="t('sidebar.moreActions')"
                    @click.stop
                    @keydown.stop
                >
                    <MoreHorizontal class="size-4" aria-hidden="true" />
                </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent class="w-48" @click.stop>
                <DropdownMenuItem
                    v-if="canMutate"
                    data-testid="session-item-more-rename"
                    @select="startRename"
                >
                    {{ t("sidebar.rename") }}
                </DropdownMenuItem>
                <DropdownMenuItem
                    v-if="canMutate && isActive"
                    data-testid="session-item-more-fork"
                    :disabled="forkBusy"
                    @select="handleFork"
                >
                    {{ forkBusy ? t("sidebar.forking") : t("sidebar.fork") }}
                </DropdownMenuItem>
                <DropdownMenuItem
                    data-testid="session-item-more-session-settings"
                    @select="openSessionSettings"
                >
                    {{ t("sessionSettings.title") }}
                </DropdownMenuItem>
                <DropdownMenuItem
                    v-if="canMutate"
                    data-testid="session-item-more-delete"
                    @select="handleDelete"
                >
                    {{ t("sidebar.delete") }}
                </DropdownMenuItem>
            </DropdownMenuContent>
        </DropdownMenu>
        <span
            v-if="pendingCount > 0"
            data-testid="session-pending-badge"
            class="inline-flex shrink-0 items-center gap-1 rounded-md border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs font-medium text-foreground"
            aria-live="polite"
        >
            <CircleAlert class="size-3" aria-hidden="true" />
            <span>{{ t("sidebar.pendingApprovalBadge") }}</span>
            <span class="tabular-nums">{{ pendingCount }}</span>
        </span>
    </div>

    <Teleport to="body">
        <div v-if="showContextMenu" class="fixed inset-0 z-50" @click="showContextMenu = false">
            <div
                class="absolute w-40 py-1 rounded-lg border bg-popover shadow-lg"
                :style="{ left: contextMenuPosition.x + 'px', top: contextMenuPosition.y + 'px' }"
            >
                <template v-if="canMutate">
                    <button
                        class="w-full px-3 py-1.5 text-left text-sm hover:bg-accent transition-colors"
                        @click="startRename"
                    >
                        {{ t("sidebar.rename") }}
                    </button>
                    <button
                        v-if="isActive"
                        type="button"
                        class="w-full px-3 py-1.5 text-left text-sm hover:bg-accent transition-colors disabled:opacity-50"
                        data-testid="session-item-fork"
                        :disabled="forkBusy"
                        @click.stop="handleFork"
                    >
                        {{ forkBusy ? t("sidebar.forking") : t("sidebar.fork") }}
                    </button>
                    <!--
                        删除的入口用中性色，红只留给确认键。
                        DEV-011:155「这个元素如果消失，用户会误操作吗？」——会，所以动作升到 L4；
                        但 L4 的红按 :153「只在【确认时】出现」。确认面已正确（SessionList.vue:343
                        在 BaseModal 内 fill-red）——入口这一侧的红是在给确认面开脱。故转中性。
                    -->
                    <button
                        class="w-full px-3 py-1.5 text-left text-sm transition-colors hover:bg-accent"
                        data-testid="session-item-delete"
                        @click="handleDelete"
                    >
                        {{ t("sidebar.delete") }}
                    </button>
                </template>
                <button
                    type="button"
                    class="w-full px-3 py-1.5 text-left text-sm hover:bg-accent transition-colors"
                    data-testid="session-item-session-settings"
                    @click.stop="openSessionSettings"
                >
                    {{ t("sessionSettings.title") }}
                </button>
            </div>
        </div>
    </Teleport>
</template>
