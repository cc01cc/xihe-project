<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { api, ApiError, type ApiOrgUnitMember } from "../../../composables/api";
import { formatPermissionAtom } from "../../../lib/permissionAtomLabels";
import { logger } from "../../../lib/logger";

/**
 * task-1406 D1（用户 2026-11-28 追认）：「他人权限不在本页展示」是**过期陈述**。
 * 读面 `GET /workspaces/{ws}/members/{userId}/effective-permissions`（task-52）一直在，
 * 只是 UI 一个调用点都没有。这里把它接上：
 *
 * <ul>
 *   <li>按**工作区**读（端点要 workspaceId），原子来自服务端 `resolveCapFor` 求值，
 *       本组件不做任何推断（D-1296 单一计算点）；</li>
 *   <li>拒绝形态只有 **404 MEMBER_NOT_FOUND**（与"不存在"同形，D-1437）⇒ 显示「无权读取」，
 *       **绝不**渲染成「该成员没有权限」；</li>
 *   <li>原子名走 `formatPermissionAtom`（`check-atom-display` 门），原始码同时保留供排查。</li>
 * </ul>
 */
const props = defineProps<{ member: ApiOrgUnitMember | null }>();
const { t } = useI18n();

type LoadState = "idle" | "loading" | "ready" | "denied" | "error";

/** 结构类型本地声明：`composables/api.ts` 的显式再导出清单不在本卡写域内。 */
type Atom = {
    actionClass: string;
    resource: string;
    sources: Array<{ source: string; roleName?: string | null }>;
};
type Projection = {
    userId: string;
    instanceCapabilities: string[];
    instancePermissions: Atom[];
    workspaces: Array<{
        workspaceId: string;
        workspaceRole: string | null;
        workspaceAdmin: boolean;
        permissions: Atom[];
    }>;
};

const workspaces = ref<Array<{ id: string; name: string }>>([]);
const workspaceId = ref("");
const state = ref<LoadState>("idle");
const detail = ref("");
const projection = ref<Projection | null>(null);

const selectedWorkspaceName = computed(
    () => workspaces.value.find((entry) => entry.id === workspaceId.value)?.name ?? "",
);

async function loadWorkspaces(): Promise<void> {
    try {
        const list = await api.listWorkspaces();
        workspaces.value = list.map((entry) => ({ id: entry.id, name: entry.name }));
    } catch (cause) {
        logger.warn("Failed to list workspaces for member atoms: " + String(cause));
        state.value = "error";
        detail.value = t("orgMembers.detailAtomsWorkspaceError");
    }
}

async function loadAtoms(): Promise<void> {
    const member = props.member;
    if (!member || !workspaceId.value) return;
    state.value = "loading";
    detail.value = "";
    projection.value = null;
    try {
        projection.value = await api.getMemberEffectivePermissions(
            workspaceId.value,
            member.memberId,
        );
        state.value = "ready";
    } catch (cause) {
        // 404 = 「无权读取」或「不是该工作区成员」，两者刻意同形（D-1437）：不许说成没权限。
        const denied = cause instanceof ApiError && cause.problem.status === 404;
        logger.warn("Failed to read member effective permissions: " + String(cause));
        if (denied) {
            state.value = "denied";
            return;
        }
        state.value = "error";
        detail.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
    }
}

function sourceLabel(source: { source: string; roleName?: string | null }): string {
    return source.roleName ? `${source.source} · ${source.roleName}` : source.source;
}

/** 展示名 + 原始码：`check-atom-display` 只认 `atomDisplayLabel(` 这个本地化入口。 */
function atomDisplayLabel(code: string): string {
    return `${formatPermissionAtom(code, t)} (${code})`;
}

watch(
    () => props.member?.memberId,
    () => {
        projection.value = null;
        detail.value = "";
        workspaceId.value = "";
        state.value = "idle";
    },
);

void loadWorkspaces();
</script>

<template>
    <section class="border-t pt-4" data-testid="org-member-detail-atoms">
        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailAtomsTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.detailAtomsSourceHint") }}
        </p>
        <Select v-model="workspaceId" :disabled="!workspaces.length">
            <SelectTrigger class="mt-2 w-full" data-testid="org-member-detail-atoms-workspace">
                <SelectValue :placeholder="t('orgMembers.detailAtomsWorkspacePlaceholder')" />
            </SelectTrigger>
            <SelectContent>
                <SelectItem v-for="entry in workspaces" :key="entry.id" :value="entry.id">
                    {{ entry.name }}
                </SelectItem>
            </SelectContent>
        </Select>
        <Button
            type="button"
            variant="outline"
            size="sm"
            class="mt-2"
            data-testid="org-member-detail-atoms-load"
            :disabled="!workspaceId || state === 'loading'"
            @click="void loadAtoms()"
        >
            {{ t("orgMembers.detailAtomsLoad") }}
        </Button>
        <p
            v-if="state === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-atoms-loading"
        >
            {{ t("orgMembers.detailAtomsLoading") }}
        </p>
        <div v-else-if="state === 'denied'" data-testid="org-member-detail-atoms-denied">
            <p class="mt-2 text-sm font-medium">{{ t("orgMembers.detailAtomsDeniedTitle") }}</p>
            <p class="mt-1 text-xs text-muted-foreground">
                {{ t("orgMembers.detailAtomsDeniedDesc") }}
            </p>
        </div>
        <div v-else-if="state === 'error'" data-testid="org-member-detail-atoms-error">
            <p class="mt-2 text-sm text-destructive">{{ t("orgMembers.detailAtomsError") }}</p>
            <p class="mt-1 font-mono text-xs break-words text-muted-foreground">{{ detail }}</p>
        </div>
        <div v-else-if="state === 'ready' && projection" class="mt-3 space-y-3">
            <div data-testid="org-member-detail-atoms-instance">
                <p class="text-xs font-medium text-muted-foreground">
                    {{ t("orgMembers.detailAtomsInstanceTitle") }}
                </p>
                <p
                    v-if="
                        !projection.instanceCapabilities.length &&
                        !projection.instancePermissions.length
                    "
                    class="mt-1 text-sm text-muted-foreground"
                    data-testid="org-member-detail-atoms-instance-empty"
                >
                    {{ t("orgMembers.detailAtomsEmpty") }}
                </p>
                <div v-else class="mt-1 flex flex-wrap gap-1">
                    <Badge
                        v-for="cap in projection.instanceCapabilities"
                        :key="'cap-' + cap"
                        variant="secondary"
                        :data-testid="'org-member-detail-atom-cap-' + cap"
                    >
                        {{ formatPermissionAtom(cap, t) }}
                    </Badge>
                </div>
                <ul class="mt-1 flex flex-col gap-1">
                    <li
                        v-for="atom in projection.instancePermissions"
                        :key="'inst-' + atom.actionClass + ':' + atom.resource"
                        class="text-sm"
                        :data-testid="'org-member-detail-atom-' + atom.actionClass"
                    >
                        <span>{{ atomDisplayLabel(atom.actionClass) }}</span>
                        <span class="ms-1 text-xs text-muted-foreground"
                            >@ {{ atom.resource }}</span
                        >
                        <span
                            v-for="source in atom.sources"
                            :key="source.source + (source.roleName ?? '')"
                            class="ms-2 text-[10px] text-muted-foreground"
                            >[{{ sourceLabel(source) }}]</span
                        >
                    </li>
                </ul>
            </div>
            <div data-testid="org-member-detail-atoms-workspace-scope">
                <p class="text-xs font-medium text-muted-foreground">
                    {{ t("orgMembers.detailAtomsWorkspaceTitle", { name: selectedWorkspaceName }) }}
                </p>
                <p
                    v-if="!projection.workspaces.length"
                    class="mt-1 text-sm text-muted-foreground"
                    data-testid="org-member-detail-atoms-workspace-empty"
                >
                    {{ t("orgMembers.detailAtomsEmpty") }}
                </p>
                <ul v-else class="mt-1 flex flex-col gap-1">
                    <li
                        v-for="row in projection.workspaces"
                        :key="row.workspaceId"
                        class="text-sm"
                        :data-testid="'org-member-detail-atoms-ws-' + row.workspaceId"
                    >
                        <span class="text-xs text-muted-foreground">{{
                            row.workspaceRole ?? "—"
                        }}</span>
                        <span v-if="row.workspaceAdmin" class="ms-1 text-xs">· admin</span>
                        <span class="ms-2 font-mono text-[10px] text-muted-foreground">{{
                            t("orgMembers.detailAtomsAtomCount", { count: row.permissions.length })
                        }}</span>
                    </li>
                </ul>
            </div>
        </div>
    </section>
</template>
