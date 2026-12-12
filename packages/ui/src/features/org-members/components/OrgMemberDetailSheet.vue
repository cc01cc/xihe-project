<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Trash2 } from "@lucide/vue";
import { type ApiOrgUnitMember } from "../../../composables/api";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";
import OrgMemberAccessSection from "./OrgMemberAccessSection.vue";
import OrgMemberInstanceAgentSection from "./OrgMemberInstanceAgentSection.vue";
import OrgMemberWorkspaceSection from "./OrgMemberWorkspaceSection.vue";
import ShortIdText from "../../../components/ShortIdText.vue";

/** 按成员类型分支；容器是居中 Dialog（`workbench` 宽档、`max-h-[80vh]` 可滚）。
 * 权限只有一份服务端求值结果，本页不交集运算。 */
const props = defineProps<{
    member: ApiOrgUnitMember | null;
    open: boolean;
    /** 成员直接挂载单元的名字；写操作护栏为 false 时隐藏按钮，原因常驻显示。 */
    unitName: string;
    canRemove?: boolean;
    blockedReason?: string;
}>();
const emit = defineEmits<{
    "update:open": [boolean];
    remove: [member: ApiOrgUnitMember];
    /** 子区块（如 Agent clone）写成功；宿主列表需重新读面。 */
    changed: [];
}>();
/** 转发子区块的写成功事件；真正的列表刷新在宿主 `OrgUnitMemberList` 的 `load`。 */
function forwardChanged(): void {
    emit("changed");
}
const { t } = useI18n();
const kindLabel = computed(() =>
    props.member?.memberKind === "human" ? t("orgMembers.kindHuman") : t("orgMembers.kindAgent"),
);
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => emit('update:open', value)">
        <DialogContent
            width="workbench"
            class="max-h-[80vh] overflow-y-auto"
            data-testid="org-member-detail-dialog"
        >
            <DialogHeader>
                <DialogTitle data-testid="org-member-detail-title">
                    {{ t("orgMembers.detailTitle") }}
                </DialogTitle>
                <DialogDescription>{{ t("orgMembers.detailDesc") }}</DialogDescription>
            </DialogHeader>

            <div
                v-if="member"
                class="flex flex-col gap-5 px-4 pb-8"
                data-testid="org-member-detail"
            >
                <!--
                    基本信息 + 所属单元 = 同一族：归属由成员视图自带的
                    orgUnitId 派生，0 次额外请求，因此它不是独立语义组，而是身份组内的子块。
                -->
                <section data-testid="org-member-detail-identity">
                    <p class="text-base font-semibold" data-testid="org-member-detail-name">
                        {{ member.displayName ?? "—" }}
                    </p>
                    <p class="mt-1 flex items-center gap-2 text-xs text-muted-foreground">
                        <span>{{ t("orgMembers.detailKindLabel") }}</span>
                        <Badge variant="secondary" data-testid="org-member-detail-kind">
                            {{ kindLabel }}
                        </Badge>
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("orgMembers.detailIdLabel") }}:
                        <!-- 成员 id 统一用短码截断，不直接印 36 字符全量 UUID。 -->
                        <span data-testid="org-member-detail-id">
                            <ShortIdText :uuid="member.memberId" />
                        </span>
                    </p>
                    <div class="mt-3 border-t pt-3" data-testid="org-member-detail-unit">
                        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailUnitLabel") }}</h3>
                        <p class="mt-1 text-sm" data-testid="org-member-detail-unit-name">
                            {{ unitName }}
                        </p>
                        <p
                            class="mt-1 text-xs text-muted-foreground"
                            data-testid="org-member-detail-unit-cost"
                        >
                            {{ t("orgMembers.detailUnitCost") }}
                        </p>
                    </div>
                </section>

                <!-- 所有智能体都是组织成员；配置面只按 memberKind 挂载。 -->
                <OrgMemberInstanceAgentSection
                    v-if="member.memberKind === 'agent_principal'"
                    :member="member"
                    @changed="forwardChanged"
                />

                <!-- 账号专属：实例级权限包（词表只出现「权限包」）。 -->
                <OrgMemberAccessSection v-if="member.memberKind === 'human'" :member="member" />

                <!-- 工作区：账号与智能体共用；加入、权限、跳转、移除都在这里。 -->
                <OrgMemberWorkspaceSection :member="member" @close="emit('update:open', false)" />

                <!--
                    动作：两个入口都接真实契约（写窗口是唯一实现点）。
                    点击动作**不关抽屉**；移除类必须有危险态。
                -->
                <section
                    class="mt-4 space-y-2 border-t pt-4"
                    data-testid="org-member-detail-actions"
                >
                    <h3 class="text-sm font-semibold">{{ t("orgMembers.detailActionsTitle") }}</h3>
                    <div class="flex flex-wrap items-center gap-2">
                        <Button
                            v-if="member?.orgUnitId && canRemove !== false"
                            type="button"
                            variant="destructive"
                            size="sm"
                            data-testid="org-member-detail-remove"
                            :disabled="!member"
                            @click="member && emit('remove', member)"
                        >
                            <Trash2 class="mr-1 size-3" aria-hidden="true" />
                            {{ t("orgMembers.detailActionRemove") }}
                        </Button>
                    </div>
                    <p
                        v-if="blockedReason"
                        class="text-xs text-muted-foreground"
                        data-testid="org-member-detail-blocked-reason"
                    >
                        {{ blockedReason }}
                    </p>
                    <p
                        class="text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-batch"
                    >
                        {{ t("orgMembers.detailActionsBatchReason") }}
                    </p>
                    <p
                        class="text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-admin"
                    >
                        {{ t("orgMembers.detailActionsAdminReason") }}
                    </p>
                </section>
            </div>

            <p
                v-else
                class="px-4 text-sm text-muted-foreground"
                data-testid="org-member-detail-empty"
            >
                {{ t("orgMembers.selectUnit") }}
            </p>
        </DialogContent>
    </Dialog>
</template>
