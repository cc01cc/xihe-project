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
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";
import OrgMemberAccessSection from "./OrgMemberAccessSection.vue";
import OrgMemberInstanceAgentSection from "./OrgMemberInstanceAgentSection.vue";
import OrgMemberWorkspaceSection from "./OrgMemberWorkspaceSection.vue";
import ShortIdText from "../../../components/ShortIdText.vue";

/**
 * task-1517 按成员类型分支（账号多一段权限包）；task-1556 容器由右侧 Sheet 改为居中 Dialog。
 * 只换容器不重排层级：宽度取 `workbench` 档（1024，不裸写 `max-w-*`），高度 `max-h-[80vh]`
 * + `overflow-y-auto`（视口相对，合形态门 R2/R1）。权限只有一份服务端求值结果，本页不交集运算。
 */
const props = defineProps<{
    /** task-1570：两种归属都挂载。`ownership` 是可选权威透传；缺失时由段内探针取权威值，不按 `memberKind` 猜。 */
    member: (ApiOrgUnitMember & { ownership?: "USER" | "INSTANCE" | null }) | null;
    open: boolean;
    /** 成员直接挂载单元的名字：调用方从树节点注册表解析；解析不到由调用方回退传 id。 */
    unitName: string;
    /** task-1474：写操作护栏；false 隐藏对应按钮，原因由 blockedReason 常驻显示。 */
    canChangeRole?: boolean;
    canRemove?: boolean;
    blockedReason?: string;
}>();
const emit = defineEmits<{
    "update:open": [boolean];
    /** task-136：写面已接真实契约 ⇒ 两个动作交给页面的写窗口（本抽屉不自己发请求）。 */
    "change-role": [member: ApiOrgUnitMember];
    remove: [member: ApiOrgUnitMember];
    /** task-1496：实例主体已退役 ⇒ 宿主重拉列表（退役后主体不应再出现在成员表里）。 */
    retired: [member: ApiOrgUnitMember];
}>();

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
                    基本信息 + 所属单元 = 同一族（task-182 J1 合并）：归属由成员视图自带的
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
                        <!-- task-1533：原先直接印 36 字符全量 UUID，是本卡点名的两套截断口径之一。 -->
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

                <!-- task-1496 拆出本组件；task-1570 删掉恒假的 ownership 门（真值由段内探针取）。 -->
                <OrgMemberInstanceAgentSection
                    v-if="member.memberKind === 'agent_principal'"
                    :member="member"
                    @retired="emit('retired', $event)"
                />

                <!-- 账号专属：实例级权限包（task-1517 词表，不再出现「角色」）。 -->
                <OrgMemberAccessSection v-if="member.memberKind === 'human'" :member="member" />

                <!-- 工作区：账号与智能体共用；加入、权限、跳转、移除都在这里。 -->
                <OrgMemberWorkspaceSection :member="member" @close="emit('update:open', false)" />

                <!--
                    动作：task-136 起两个入口都接真实契约（写窗口是唯一实现点）。
                    task-1407 F3：点击**不再关抽屉**；task-1407 F4：移除类必须有危险态。
                -->
                <DialogFooter
                    class="mt-4 border-t p-0 pt-4"
                    data-testid="org-member-detail-actions"
                >
                    <h3 class="text-sm font-semibold">{{ t("orgMembers.detailActionsTitle") }}</h3>
                    <div class="mt-2 flex flex-wrap items-center gap-2">
                        <Button
                            v-if="
                                member?.memberKind === 'human' &&
                                member.orgUnitId &&
                                canChangeRole !== false
                            "
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="org-member-detail-change-role"
                            :disabled="!member"
                            @click="member && emit('change-role', member)"
                        >
                            {{ t("orgMembers.detailActionChangeRole") }}
                        </Button>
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
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="org-member-detail-blocked-reason"
                    >
                        {{ blockedReason }}
                    </p>
                    <p
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-batch"
                    >
                        {{ t("orgMembers.detailActionsBatchReason") }}
                    </p>
                    <p
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-admin"
                    >
                        {{ t("orgMembers.detailActionsAdminReason") }}
                    </p>
                </DialogFooter>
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
