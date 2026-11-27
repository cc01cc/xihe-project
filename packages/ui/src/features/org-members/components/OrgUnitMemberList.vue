<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import { Switch } from "../../../components/ui/switch";
import {
    api,
    ApiError,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
} from "../../../composables/api";
import {
    classifyOrgTreeError,
    orgUnitNames,
    resolveOrgUnitNames,
    type OrgTreeErrorKind,
} from "../composables/useOrgUnitTree";
import { useAuthStore } from "../../../stores/auth";
import OrgMemberDetailSheet from "./OrgMemberDetailSheet.vue";
import OrgUnitMemberCreateDialog from "./OrgUnitMemberCreateDialog.vue";

const props = defineProps<{
    unit: ApiOrgUnitNode | null;
    /** 写操作成功后的重取令牌（J5）。 */
    refreshToken?: number;
}>();
/**
 * 详情面板的两个写入口落到页面的写窗口上（一个操作只有一处实现）⇒ 这里只转发意图，
 * 不自己发请求。
 */
const emit = defineEmits<{
    "request-write": [mode: "remove-member" | "roles", member: ApiOrgUnitMember];
}>();
const { t } = useI18n();
const auth = useAuthStore();

/**
 * task-1400 M3「超管标识」：列表契约只给 `memberKind/memberId/displayName`，**不携带**
 * 别人的实例身份；能从本地确定知道的只有「这一行是不是我自己，而我是实例超管」。
 * 因此只给本人显示标记，不按 displayName 猜、也不给其他人编造身份。
 */
function isSelfSuperAdmin(member: ApiOrgUnitMember): boolean {
    return auth.isInstanceSuper && !!auth.user && member.memberId === auth.user.id;
}

const members = ref<ApiOrgUnitMember[]>([]),
    loading = ref(false),
    error = ref<OrgTreeErrorKind | "">(""),
    errorDetail = ref(""),
    /**
     * 设计裁定（design §5.1）：「含子单元成员」默认开 —— 避免"点了父节点以为看全了"。
     *
     * **刻意不持久化**：开关只作用于当前这次列表查询（每次进页面都回到「含」）。
     * 理由：持久化会把「上次关过」变成一个用户想不起来的隐性状态，从而**重新制造**
     * "点了父节点发现人少了"这个要修的体验；默认开 + 可见的勾选框，语义比记忆用户偏好更稳。
     */
    includeDescendants = ref(true);

/** 并发读的落地守卫：unit / 开关快速切换时只让最后一次结果写进表格。 */
let loadSeq = 0;

async function load() {
    if (!props.unit) return;
    const unit = props.unit;
    const seq = ++loadSeq;
    loading.value = true;
    error.value = "";
    errorDetail.value = "";
    try {
        const rows = await api.listOrgUnitMembers(unit.id, {
            includeDescendants: includeDescendants.value,
        });
        // task-922 A：读面只带 orgUnitId；未展开的单元不在树的注册表里 ⇒ 先把这些名字补齐，
        // 再落表。否则「所在单元」列会显示 UUID（而切换开关并不会把树展开）。
        await resolveOrgUnitNames(
            unit,
            rows.map((row) => row.orgUnitId),
        );
        if (seq !== loadSeq) return;
        members.value = rows;
    } catch (cause) {
        if (seq !== loadSeq) return;
        error.value = classifyOrgTreeError(cause);
        errorDetail.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
        members.value = [];
    } finally {
        if (seq === loadSeq) loading.value = false;
    }
}

watch(
    () => [props.unit?.id, includeDescendants.value],
    () => void load(),
    { immediate: true },
);

/** 写后重取（J5）：只换令牌不换 unit ⇒ 上面的 watch 不会触发，需要单独一条。 */
watch(
    () => props.refreshToken,
    () => void load(),
);

/**
 * 成员行的「所在单元」解析：树节点注册表 + 本表按需补齐（`resolveOrgUnitNames`）。
 * 真的解析不到时给 em dash —— **不把 UUID 当名字显示**（task-922 A 的判据）。
 */
function unitDisplayName(id: string): string {
    return orgUnitNames.value.get(id) ?? "—";
}

/**
 * task-43：成员**详情面**（抽屉）。点开 = 只读视图：工作区成员角色 / 访问角色绑定 /
 * 权限可得性（B 形态）/ 所属单元 —— 四段各自的数据来源不同，见 `OrgMemberDetailSheet` 的头注释。
 */
const detailMember = ref<ApiOrgUnitMember | null>(null);
const detailUnitName = ref("");
const detailOpen = ref(false);
/** task-1400 M5：表头的「＋ 新建成员」→ 单表单对话框（类型是表单里的字段）。 */
const createOpen = ref(false);

function onDetailChangeRole(member: ApiOrgUnitMember): void {
    detailOpen.value = false;
    emit("request-write", "roles", member);
}

function onDetailRemove(member: ApiOrgUnitMember): void {
    detailOpen.value = false;
    emit("request-write", "remove-member", member);
}

function openDetail(member: ApiOrgUnitMember) {
    detailMember.value = member;
    detailUnitName.value = unitDisplayName(member.orgUnitId);
    detailOpen.value = true;
}

const errorTitle = computed(() =>
    error.value === "not-found"
        ? t("orgMembers.notFoundTitle")
        : error.value === "forbidden"
          ? t("orgMembers.atomDeniedTitle")
          : t("orgMembers.membersError"),
);
const errorDesc = computed(() =>
    error.value === "not-found"
        ? t("orgMembers.notFoundDesc")
        : error.value === "forbidden"
          ? t("orgMembers.atomDeniedDesc")
          : errorDetail.value,
);
</script>

<template>
    <div class="flex h-full min-h-0 flex-col" data-testid="org-member-list">
        <div class="flex flex-wrap items-center gap-3 border-b px-4 py-3">
            <div class="min-w-0">
                <p class="truncate text-sm font-semibold" data-testid="org-member-scope">
                    {{ unit ? unit.name : t("orgMembers.membersTitle") }}
                </p>
            </div>
            <label
                class="ms-auto flex items-center gap-2 text-sm text-muted-foreground"
                :title="t('orgMembers.includeDescendantsTitle')"
            >
                {{ t("orgMembers.includeDescendants") }}
                <Switch
                    :model-value="includeDescendants"
                    data-testid="org-member-descendants"
                    @update:model-value="includeDescendants = $event"
                />
            </label>
            <Button
                type="button"
                variant="outline"
                size="sm"
                data-testid="org-member-create"
                :disabled="!unit"
                @click="createOpen = true"
            >
                {{ t("orgMembers.createEntry") }}
            </Button>
        </div>
        <div class="min-h-0 flex-1 overflow-y-auto">
            <p v-if="!unit" data-testid="org-member-hint" class="p-4 text-sm text-muted-foreground">
                {{ t("orgMembers.selectUnit") }}
            </p>
            <p
                v-else-if="loading"
                data-testid="org-member-loading"
                class="p-4 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.membersLoading") }}
            </p>
            <div v-else-if="error" data-testid="org-member-error" class="p-4">
                <p class="text-sm font-medium">{{ errorTitle }}</p>
                <p class="mt-1 text-sm text-muted-foreground">{{ errorDesc }}</p>
                <button
                    v-if="error === 'other'"
                    type="button"
                    data-testid="org-member-retry"
                    class="mt-2 rounded-md border px-2 py-1 text-sm hover:bg-accent"
                    @click="void load()"
                >
                    {{ t("orgMembers.retry") }}
                </button>
            </div>
            <p
                v-else-if="!members.length"
                data-testid="org-member-empty"
                class="p-4 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.membersEmpty") }}
            </p>
            <table v-else class="w-full text-sm" data-testid="org-member-table">
                <thead>
                    <tr class="border-b text-left text-muted-foreground">
                        <th class="px-4 py-2 font-medium">{{ t("orgMembers.colName") }}</th>
                        <th class="px-4 py-2 font-medium">{{ t("orgMembers.colKind") }}</th>
                        <th class="px-4 py-2 font-medium">{{ t("orgMembers.colUnit") }}</th>
                    </tr>
                </thead>
                <tbody>
                    <tr
                        v-for="member in members"
                        :key="member.memberKind + ':' + member.memberId"
                        class="border-b last:border-0"
                        :data-testid="'org-member-row-' + member.memberId"
                    >
                        <td class="px-4 py-2">
                            <button
                                type="button"
                                class="text-left underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50 rounded-sm"
                                :data-testid="'org-member-open-' + member.memberId"
                                @click="openDetail(member)"
                            >
                                {{ member.displayName ?? "—" }}
                            </button>
                            <Badge
                                v-if="isSelfSuperAdmin(member)"
                                variant="outline"
                                class="ms-2"
                                :data-testid="'org-member-super-' + member.memberId"
                            >
                                {{ t("orgMembers.superAdminBadge") }}
                            </Badge>
                        </td>
                        <td class="px-4 py-2">
                            <Badge
                                variant="secondary"
                                :data-testid="'org-member-kind-' + member.memberId"
                            >
                                {{
                                    member.memberKind === "human"
                                        ? t("orgMembers.kindHuman")
                                        : t("orgMembers.kindAgent")
                                }}
                            </Badge>
                        </td>
                        <td class="px-4 py-2" :data-testid="'org-member-unit-' + member.memberId">
                            {{ unitDisplayName(member.orgUnitId) }}
                        </td>
                    </tr>
                </tbody>
            </table>
        </div>
        <OrgMemberDetailSheet
            :member="detailMember"
            :open="detailOpen"
            :unit-name="detailUnitName"
            @update:open="detailOpen = $event"
            @change-role="onDetailChangeRole"
            @remove="onDetailRemove"
        />
        <OrgUnitMemberCreateDialog
            :unit="unit"
            :open="createOpen"
            :refresh="load"
            @update:open="createOpen = $event"
        />
    </div>
</template>
