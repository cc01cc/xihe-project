<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Trash2 } from "@lucide/vue";
import { type ApiOrgUnitMember } from "../../../composables/api";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetFooter,
    SheetHeader,
    SheetTitle,
} from "../../../components/ui/sheet";
import OrgMemberAccessSection from "./OrgMemberAccessSection.vue";
import OrgMemberInstanceAgentSection from "./OrgMemberInstanceAgentSection.vue";
import OrgMemberWorkspaceSection from "./OrgMemberWorkspaceSection.vue";
import ShortIdText from "../../../components/ShortIdText.vue";

/**
 * task-1517：组织成员详情抽屉，按成员类型分支。
 *
 * <ul>
 *   <li><b>账号</b>：基本信息 → 所属单元 → 实例级权限包 → 工作区 → 可执行动作；</li>
 *   <li><b>智能体</b>：基本信息 → 所属单元 → 工作区 → 可执行动作。</li>
 * </ul>
 *
 * <p>工作区相关（加入、权限三段式、跳转、移除）全部收进 `OrgMemberWorkspaceSection`；
 * 智能体不再渲染工作区成员角色、实例级绑定与权限原子三段。权限只有一份服务端求值结果，
 * 本页不做交集运算。</p>
 *
 * <p><b>所属单元的代价写清</b>：本卡只显示成员**直接挂载**的单元（`orgUnitId` 自带，
 * 0 次额外请求）。往上到根需要逐级查询（每级 1 次），故不推算链路，并在界面上写明。</p>
 */
const props = defineProps<{
    /** task-1496：列表行额外带 `ownership`（主体目录派生）。实例主体区只在 `INSTANCE` 时出现。 */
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
    <Sheet :open="open" @update:open="(value: boolean) => emit('update:open', value)">
        <SheetContent side="right" width="config" class="w-full overflow-y-auto">
            <SheetHeader>
                <SheetTitle data-testid="org-member-detail-title">
                    {{ t("orgMembers.detailTitle") }}
                </SheetTitle>
                <SheetDescription>{{ t("orgMembers.detailDesc") }}</SheetDescription>
            </SheetHeader>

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

                <!-- task-1496：「实例主体」写面独立成组件，避免把本抽屉推过 file-size 阈值。 -->
                <OrgMemberInstanceAgentSection
                    v-if="
                        member.memberKind === 'agent_principal' && member.ownership === 'INSTANCE'
                    "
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
                <SheetFooter class="mt-4 border-t p-0 pt-4" data-testid="org-member-detail-actions">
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
                </SheetFooter>
            </div>

            <p
                v-else
                class="px-4 text-sm text-muted-foreground"
                data-testid="org-member-detail-empty"
            >
                {{ t("orgMembers.selectUnit") }}
            </p>
        </SheetContent>
    </Sheet>
</template>
