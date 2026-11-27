<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import { api, ApiError, type ApiBindingRow, type ApiOrgUnitMember } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { useAuthStore } from "../../../stores/auth";

/**
 * task-1406 D3：访问角色绑定（实例级）**改可写**。
 *
 * <p>为什么不是"逐个勾权限原子"：直授面 `/principal-grants/{username}` 已被刻意退役
 * （410 tombstone，V88 收窄 `ck_grants_source` 后 `source='direct'` 不再合法）——
 * 能力改由**访问角色绑定**授予。所以这里写的是 `PUT /api/v1/bindings?scope=instance`，
 * 不是恢复直授。</p>
 *
 * <p><b>全量替换语义</b>：PUT 覆盖整个 scope 的绑定集合，所以提交时要把**其他人的行原样带回**，
 * 只替换本成员的那几行。少带一行就等于把别人解绑 —— 这是本组件最容易踩的坑。</p>
 */
const props = defineProps<{ member: ApiOrgUnitMember | null }>();
const { t } = useI18n();
const auth = useAuthStore();

type LoadState = "idle" | "pending" | "unread" | "gated" | "loading" | "ready" | "error" | "agent";

const state = ref<LoadState>("idle");
const allRows = ref<ApiBindingRow[]>([]);
const presets = ref<Array<{ id: string; label: string }>>([]);
const selected = ref<string[]>([]);
const problem = ref("");
const busy = ref(false);

const memberRows = computed(() =>
    allRows.value.filter((row) => row.subjectId === props.member?.memberId),
);
const subjectType = computed(() => memberRows.value[0]?.subjectType ?? "user");

async function load(): Promise<void> {
    const member = props.member;
    allRows.value = [];
    selected.value = [];
    problem.value = "";
    if (!member) {
        state.value = "idle";
        return;
    }
    if (member.memberKind !== "human") {
        // 智能体的绑定是**工作区范围**（D-1274 五态），实例级面板对它不适用 —— 见文案三段。
        state.value = "agent";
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
        const [set, catalog] = await Promise.all([api.getBindings("instance"), api.listPresets()]);
        allRows.value = set.bindings;
        presets.value = catalog.map((preset) => ({ id: preset.id, label: preset.displayName }));
        selected.value = set.bindings
            .filter((row) => row.subjectId === member.memberId)
            .map((row) => row.roleId);
        state.value = "ready";
    } catch (cause) {
        logger.warn(
            "Failed to read instance bindings for the member detail sheet: " + String(cause),
        );
        state.value = "error";
        problem.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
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
        problem.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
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
    <section class="border-t pt-4" data-testid="org-member-detail-access-role">
        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailAccessRoleTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">{{ t("orgMembers.detailAccessRoleDesc") }}</p>
        <p
            v-if="state === 'agent'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-access-role-agent"
        >
            {{ t("orgMembers.detailAccessRoleAgent") }}
        </p>
        <p
            v-else-if="state === 'pending'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-access-role-pending"
        >
            {{ t("orgMembers.detailAccessRolePending") }}
        </p>
        <p
            v-else-if="state === 'unread'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-access-role-unread"
        >
            {{ t("orgMembers.detailAccessRoleUnread") }}
        </p>
        <p
            v-else-if="state === 'gated'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-access-role-gated"
        >
            {{ t("orgMembers.detailAccessRoleGated") }}
        </p>
        <p
            v-else-if="state === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-access-role-loading"
        >
            {{ t("orgMembers.detailAccessRoleLoading") }}
        </p>
        <template v-else-if="state === 'ready'">
            <p
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-access-role-writable"
            >
                {{ t("orgMembers.detailAccessRoleWritable") }}
            </p>
            <ul class="mt-2 flex max-h-52 flex-col gap-1 overflow-y-auto">
                <li
                    v-for="preset in presets"
                    :key="preset.id"
                    class="flex items-center gap-2 text-sm"
                >
                    <input
                        type="checkbox"
                        :checked="selected.includes(preset.id)"
                        :data-testid="'org-member-detail-access-role-pick-' + preset.id"
                        @change="toggle(preset.id, ($event.target as HTMLInputElement).checked)"
                    />
                    <span class="min-w-0 truncate">{{ preset.label }}</span>
                    <code class="ms-auto font-mono text-[10px] text-muted-foreground">{{
                        preset.id
                    }}</code>
                </li>
                <li
                    v-if="!presets.length"
                    class="text-sm text-muted-foreground"
                    data-testid="org-member-detail-access-role-empty"
                >
                    {{ t("orgMembers.detailAccessRoleEmpty") }}
                </li>
            </ul>
            <Button
                type="button"
                size="sm"
                class="mt-2"
                data-testid="org-member-detail-access-role-save"
                :disabled="busy"
                @click="void save()"
            >
                {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.detailAccessRoleSave") }}
            </Button>
            <p
                v-if="problem"
                class="mt-2 font-mono text-xs break-words text-destructive"
                data-testid="org-member-detail-access-role-problem"
            >
                {{ problem }}
            </p>
        </template>
        <p
            v-else-if="state === 'error'"
            class="mt-2 text-sm text-destructive"
            data-testid="org-member-detail-access-role-error"
        >
            {{ t("orgMembers.detailAccessRoleError") }}
        </p>
    </section>
</template>
