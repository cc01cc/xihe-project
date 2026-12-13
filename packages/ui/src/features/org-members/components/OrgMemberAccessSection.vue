<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useQueryClient } from "@tanstack/vue-query";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import { Checkbox } from "../../../components/ui/checkbox";
import { Label } from "../../../components/ui/label";
import { ScrollArea } from "../../../components/ui/scroll-area";
import {
    api,
    ApiError,
    type ApiBindingRow,
    type ApiOrgUnitMember,
    type ApiPresetAtom,
} from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { useAuthStore } from "../../../stores/auth";
import { presetErrorMessage } from "../../../components/settings/roleErrorMessages";
import {
    fetchInstanceBindings,
    fetchPresets,
    rbacQueryKeys,
} from "../../../composables/queries/rbacQueries";

/**
 * 账号的自身权限包段。
 *
 * <p>词表只出现「权限包」：`roleName` 仍随绑定的内部标识存在，但本组件不渲染它。
 * 每个包就地列出包含的能力原子，用户看到的是「这个包能做什么」而不是内部角色名。</p>
 *
 * <p><b>全量替换语义</b>：PUT 覆盖整个 scope 的绑定集合，所以提交时要把**其他人的行原样带回**，
 * 只替换本成员的那几行。少带一行就等于把别人解绑 —— 这是本组件最容易踩的坑。</p>
 */
const props = defineProps<{ member: ApiOrgUnitMember | null }>();
const t = useT();
const runtimeT = useRuntimeT();
const auth = useAuthStore();
const queryClient = useQueryClient();

type LoadState = "idle" | "pending" | "unread" | "gated" | "loading" | "ready" | "error";

const state = ref<LoadState>("idle");
const allRows = ref<ApiBindingRow[]>([]);
const presets = ref<Array<{ id: string; label: string; atoms: ApiPresetAtom[] }>>([]);
const selected = ref<string[]>([]);
const problem = ref("");
const busy = ref(false);

function permissionPackErrorMessage(cause: unknown): string {
    return presetErrorMessage(cause, (key) => {
        if (cause instanceof ApiError && cause.problem?.code === "LAST_OWNER") {
            return t("workspace.membersLastOwner");
        }
        return runtimeT(key);
    });
}

const memberRows = computed(() =>
    allRows.value.filter((row) => row.subjectId === props.member?.memberId),
);
const subjectType = computed(() => memberRows.value[0]?.subjectType ?? "user");

async function load(): Promise<void> {
    const member = props.member;
    allRows.value = [];
    selected.value = [];
    problem.value = "";
    if (!member || member.memberKind !== "human") {
        // 智能体没有自身权限包；本段只由抽屉的人类分支渲染。
        state.value = "idle";
        return;
    }
    state.value = "pending";
    const projectionReady = await auth.ensureSelfPermissions();
    if (!projectionReady) {
        state.value = "unread";
        return;
    }
    if (!auth.canManageRoles) {
        state.value = "gated";
        return;
    }
    state.value = "loading";
    try {
        // 与成员写护栏共用一份实例绑定缓存：护栏先取过（本页的成员列表会先挂载）就直接命中，
        // 不再为同一个抽屉再发一次 GET。角色预设同理走 rbac 键族。
        const [set, catalog] = await Promise.all([
            queryClient.fetchQuery({
                queryKey: rbacQueryKeys.instanceBindings(),
                queryFn: fetchInstanceBindings,
            }),
            queryClient.fetchQuery({ queryKey: rbacQueryKeys.presets(), queryFn: fetchPresets }),
        ]);
        allRows.value = set.bindings;
        presets.value = catalog.map((preset) => ({
            id: preset.id,
            label: preset.displayName,
            atoms: preset.atoms,
        }));
        selected.value = set.bindings
            .filter((row) => row.subjectId === member.memberId)
            .map((row) => row.roleId);
        state.value = "ready";
    } catch (cause) {
        logger.warn(
            "Failed to read instance bindings for the member detail sheet: " + String(cause),
        );
        state.value = "error";
        problem.value = permissionPackErrorMessage(cause);
    }
}

function toggle(roleId: string, checked: boolean): void {
    const next = new Set(selected.value);
    if (checked) next.add(roleId);
    else next.delete(roleId);
    selected.value = [...next];
}

async function save(): Promise<void> {
    const member = props.member;
    if (!member || busy.value) return;
    busy.value = true;
    problem.value = "";
    try {
        // 保留其他人的行，只替换本成员的行 —— PUT 是全量替换语义。
        const kept = allRows.value
            .filter((row) => row.subjectId !== member.memberId)
            .map((row) => ({
                subjectType: row.subjectType,
                subjectId: row.subjectId,
                roleId: row.roleId,
            }));
        const mine = selected.value.map((roleId) => ({
            subjectType: subjectType.value,
            subjectId: member.memberId,
            roleId,
        }));
        await api.replaceBindings("instance", null, [...kept, ...mine]);
        await load();
    } catch (cause) {
        problem.value = permissionPackErrorMessage(cause);
    } finally {
        busy.value = false;
    }
}

watch(
    () => [props.member?.memberId, props.member?.memberKind],
    () => void load(),
    { immediate: true },
);
</script>

<template>
    <section
        v-if="member?.memberKind === 'human'"
        class="border-t pt-4"
        data-testid="org-member-detail-permission-pack"
    >
        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailPackTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">{{ t("orgMembers.detailPackDesc") }}</p>
        <p
            v-if="state === 'pending'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-permission-pack-pending"
        >
            {{ t("orgMembers.detailPackPending") }}
        </p>
        <p
            v-else-if="state === 'unread'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-permission-pack-unread"
        >
            {{ t("orgMembers.detailPackUnread") }}
        </p>
        <p
            v-else-if="state === 'gated'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-permission-pack-gated"
        >
            {{ t("orgMembers.detailPackGated") }}
        </p>
        <p
            v-else-if="state === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-permission-pack-loading"
        >
            {{ t("orgMembers.detailPackLoading") }}
        </p>
        <template v-else-if="state === 'ready'">
            <p
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-permission-pack-writable"
            >
                {{ t("orgMembers.detailPackWritable") }}
            </p>
            <!--
                固定高度无边界 ⇒ 用户读不出「这里还能滚」，5 项时底部被切半行。
                改为带边框的滚动区（栈内 ScrollArea，不自造滚动样式）。

                高度口径：条目节距 = `min-h-16`（4rem）+ `gap-1`（0.25rem）= 4.25rem。
                6 项内容 = 6×4rem + 5×0.25rem = 25.25rem；加边框上下各 1px ⇒ 窗口 25.375rem。
                窗口止于第 6 项底边、第 7 项起点之前，底部没有半行。
                该高度只在条目超过 6 时启用（此时必然溢出、滚动条可见）；6 项以内不设高度，
                容器贴合内容，不留空白。纵向不留内边距（`px-2` 只留横向），
                否则窗口会被内边距推离整项边界而露出半行。
            -->
            <ScrollArea
                class="mt-2 rounded-md border"
                :class="presets.length > 6 ? 'h-[25.375rem]' : ''"
            >
                <ul class="flex flex-col gap-1 px-2">
                    <li
                        v-for="preset in presets"
                        :key="preset.id"
                        class="flex min-h-16 flex-col justify-center rounded-md border p-2"
                        :data-testid="'org-member-detail-permission-pack-' + preset.id"
                    >
                        <div class="flex items-center gap-2">
                            <Checkbox
                                :id="'org-member-detail-permission-pack-pick-' + preset.id"
                                :model-value="selected.includes(preset.id)"
                                :data-testid="'org-member-detail-permission-pack-pick-' + preset.id"
                                @update:model-value="toggle(preset.id, $event === true)"
                            />
                            <Label
                                :for="'org-member-detail-permission-pack-pick-' + preset.id"
                                class="min-w-0 flex-1 truncate text-sm font-normal"
                            >
                                {{ preset.label }}
                            </Label>
                            <span class="ms-auto text-[10px] text-muted-foreground">
                                {{
                                    t("orgMembers.detailPackAtomCount", {
                                        count: preset.atoms.length,
                                    })
                                }}
                            </span>
                        </div>
                        <details class="ms-6 mt-1">
                            <summary class="cursor-pointer text-xs text-muted-foreground">
                                {{ t("orgMembers.detailPackShowAtoms") }}
                            </summary>
                            <div v-if="preset.atoms.length" class="mt-1 flex flex-wrap gap-1">
                                <Badge
                                    v-for="atom in preset.atoms"
                                    :key="preset.id + '-' + atom.name"
                                    variant="secondary"
                                >
                                    {{ atom.displayName ?? atom.name }}
                                </Badge>
                            </div>
                            <p v-else class="mt-1 text-xs text-muted-foreground">
                                {{ t("orgMembers.detailPackNoAtoms") }}
                            </p>
                        </details>
                    </li>
                    <li
                        v-if="!presets.length"
                        class="text-sm text-muted-foreground"
                        data-testid="org-member-detail-permission-pack-empty"
                    >
                        {{ t("orgMembers.detailPackEmpty") }}
                    </li>
                </ul>
            </ScrollArea>
            <Button
                type="button"
                size="sm"
                class="mt-2"
                data-testid="org-member-detail-permission-pack-save"
                :disabled="busy"
                @click="void save()"
            >
                {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.detailPackSave") }}
            </Button>
            <p
                v-if="problem"
                class="mt-2 font-mono text-xs break-words text-destructive"
                data-testid="org-member-detail-permission-pack-problem"
            >
                {{ problem }}
            </p>
        </template>
        <p
            v-else-if="state === 'error'"
            class="mt-2 text-sm text-destructive"
            data-testid="org-member-detail-permission-pack-error"
        >
            {{ t("orgMembers.detailPackError") }}
        </p>
    </section>
</template>
