<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Pencil } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Popover, PopoverContent, PopoverTrigger } from "../../../components/ui/popover";
import type { ApiOrgUnitMember } from "../../../composables/api";
import OrgMemberReasonHint from "./OrgMemberReasonHint.vue";

/**
 * task-1449：成员表的「角色」列（行内可编辑）。
 *
 * <p>这里的「角色」是**实例级访问角色绑定**（`/bindings?scope=instance`），与单元上的
 * preset-bindings 不是同一条轴：成员行能用它逐人改，而单元级整集写入没有读面、基线不可知。
 * 面板本身只负责草稿与弹层；读面加载与全量替换（保留其他人的行）由父组件完成。</p>
 */
const props = defineProps<{
    member: ApiOrgUnitMember;
    roles: ReadonlyArray<{ id: string; name: string }>;
    presets: ReadonlyArray<{ id: string; name: string }>;
    state: "idle" | "loading" | "gated" | "error" | "ready";
    busy?: boolean;
    problem?: string;
    open?: boolean;
    /** task-1474：自己/权限不足时只展示角色与原因，不打开编辑层。 */
    blockedReason?: string;
}>();
const emit = defineEmits<{
    save: [roleIds: string[]];
    "update:open": [value: boolean];
}>();
const { t } = useI18n();

const innerOpen = ref(false);
const draft = ref<string[]>([]);

watch(
    () => props.open,
    (value) => {
        if (value === undefined) return;
        innerOpen.value = value;
        if (value) draft.value = props.roles.map((role) => role.id);
    },
    { immediate: true },
);

const roleKey = computed(() => props.roles.map((role) => role.id).join(","));
watch(roleKey, () => {
    if (innerOpen.value) draft.value = props.roles.map((role) => role.id);
});

function onOpenChange(value: boolean): void {
    innerOpen.value = value;
    emit("update:open", value);
    if (value) draft.value = props.roles.map((role) => role.id);
}

function toggle(roleId: string, checked: boolean): void {
    const next = new Set(draft.value);
    if (checked) next.add(roleId);
    else next.delete(roleId);
    draft.value = [...next];
}

const roleNames = computed(() => props.roles.map((role) => role.name).join(" / "));
const editable = computed(
    () => props.member.memberKind === "human" && props.state === "ready" && !props.blockedReason,
);

const stateReason = computed(() => {
    if (props.state === "loading") return t("orgMembers.roleLoading");
    if (props.state === "gated") return t("orgMembers.roleGated");
    if (props.state === "error") return t("orgMembers.roleUnread");
    return "";
});
</script>

<template>
    <div
        class="group flex min-w-0 items-center gap-1 whitespace-nowrap"
        data-testid="org-member-role-cell"
    >
        <template v-if="member.memberKind === 'agent_principal'">
            <span class="text-xs text-muted-foreground">{{ t("orgMembers.roleAgentScoped") }}</span>
            <OrgMemberReasonHint
                :reason="blockedReason || t('orgMembers.batchAgentRole')"
                :testid="'org-member-role-reason-' + member.memberId"
                icon="info"
            />
        </template>
        <template v-else-if="state === 'loading'">
            <span class="text-xs text-muted-foreground">
                {{ t("orgMembers.roleLoadingShort") }}
            </span>
            <OrgMemberReasonHint
                :reason="stateReason"
                :testid="'org-member-role-reason-' + member.memberId"
                icon="loading"
            />
        </template>
        <template v-else-if="state === 'gated'">
            <span class="text-xs text-muted-foreground">
                {{ t("orgMembers.roleBlockedShort") }}
            </span>
            <OrgMemberReasonHint
                :reason="stateReason"
                :testid="'org-member-role-reason-' + member.memberId"
            />
        </template>
        <template v-else-if="state === 'error'">
            <span class="text-xs text-muted-foreground">
                {{ t("orgMembers.roleBlockedShort") }}
            </span>
            <OrgMemberReasonHint
                :reason="stateReason"
                :testid="'org-member-role-reason-' + member.memberId"
                icon="alert"
                tone="danger"
            />
        </template>
        <span v-else-if="state === 'idle'" class="text-xs text-muted-foreground">—</span>
        <template v-else-if="blockedReason">
            <span class="min-w-0 truncate text-xs">
                {{ roleNames || t("orgMembers.roleNone") }}
            </span>
            <!-- task-1558 裁定 ①：这一枚锁与操作列的 ReasonHint 同源（ready 态下只会是 guardSelf），
                 同一行重复两枚 ⇒ 去重收在角色列这一侧，原因只留操作列那一枚。角色名照常显示。 -->
        </template>
        <Popover v-else :open="innerOpen" @update:open="onOpenChange">
            <PopoverTrigger as-child>
                <button
                    type="button"
                    class="inline-flex max-w-full min-w-0 items-center gap-1 rounded-sm text-left text-xs underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
                    :title="editable ? t('orgMembers.roleEdit') : undefined"
                    :aria-label="t('orgMembers.roleEdit')"
                    :data-testid="'org-member-role-' + member.memberId"
                >
                    <span class="min-w-0 truncate">
                        {{ roleNames || t("orgMembers.roleNone") }}
                    </span>
                    <Pencil
                        v-if="editable"
                        class="size-3 shrink-0 opacity-0 transition group-hover:opacity-100 group-focus-within:opacity-100"
                        aria-hidden="true"
                    />
                </button>
            </PopoverTrigger>
            <PopoverContent class="w-64" align="start">
                <div class="space-y-2">
                    <div>
                        <p class="text-sm font-medium">{{ t("orgMembers.rolePopoverTitle") }}</p>
                        <p class="mt-1 text-xs text-muted-foreground">
                            {{ t("orgMembers.rolePopoverHint") }}
                        </p>
                    </div>
                    <ul class="max-h-52 space-y-1 overflow-y-auto">
                        <li
                            v-for="preset in presets"
                            :key="preset.id"
                            class="flex items-center gap-2 text-sm"
                            :title="preset.id"
                        >
                            <input
                                type="checkbox"
                                :checked="draft.includes(preset.id)"
                                :data-testid="`org-member-role-pick-${member.memberId}-${preset.id}`"
                                @change="
                                    toggle(preset.id, ($event.target as HTMLInputElement).checked)
                                "
                            />
                            <span class="min-w-0 truncate">{{ preset.name }}</span>
                        </li>
                        <li
                            v-if="presets.length === 0"
                            class="text-xs text-muted-foreground"
                            data-testid="org-member-role-empty"
                        >
                            {{ t("orgMembers.roleNoneAvailable") }}
                        </li>
                    </ul>
                    <p
                        v-if="problem"
                        class="text-xs break-words text-destructive"
                        :data-testid="`org-member-role-problem-${member.memberId}`"
                    >
                        {{ problem }}
                    </p>
                    <div class="flex justify-end gap-2">
                        <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            :disabled="busy"
                            @click="onOpenChange(false)"
                        >
                            {{ t("orgMembers.writeCancel") }}
                        </Button>
                        <Button
                            type="button"
                            size="sm"
                            :disabled="busy"
                            :data-testid="'org-member-role-save-' + member.memberId"
                            @click="emit('save', draft)"
                        >
                            {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.roleSave") }}
                        </Button>
                    </div>
                </div>
            </PopoverContent>
        </Popover>
    </div>
</template>
