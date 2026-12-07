<script setup lang="ts">
import { computed, ref, useId, useTemplateRef } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { api, ApiError, type MemberAssignableRole } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { withErrorCode } from "../../../lib/errorMessages";
import { usernameError } from "../../../lib/principalName";
import { Button } from "../../../components/ui/button";
import WorkspaceMemberCandidateCombobox from "./WorkspaceMemberCandidateCombobox.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";

/**
 * task-1561：本组件从「成员列表 + 加人表单」收窄为**只负责加人表单**。
 *
 * <p>为什么：task-1561 把人类行与智能体行合并成一份可编辑表格，表格宿主是
 * `WorkspaceMembersView.vue`（单一 `DataTable`）。若本组件仍渲染自己的成员列表，页面就会
 * 重新出现「人类容器 + 智能体容器」两套列表 —— 正是用户批注「UI 一团糟」的形态。故列表、
 * 改角色、移除确认全部迁到页面，本组件只保留加人表单（BL-344 三态语义不变）。</p>
 *
 * <p>BL-344：表单**永远挂载**（无 v-if）——`undefined`（能力未解析）时可见但控件禁用，
 * `true`（确定只读）时用 `hidden` 类留在 DOM 但不显示。成功加人后 emit `added`，由页面重取列表。</p>
 */
const props = withDefaults(
    defineProps<{
        workspaceId: string;
        /** 三态：`undefined` = 能力未解析（可见但禁用）；`true` = 确定只读（隐藏）。 */
        readonly?: boolean;
    }>(),
    { readonly: undefined },
);

const emit = defineEmits<{ added: [] }>();

const addFormInteractive = computed(() => props.readonly === false);

const { t } = useI18n();

const addRowContainer = useTemplateRef<HTMLElement>("addRowContainer");

/** 空态主行动的落点：只聚焦既有输入，不新增第二份加人表单。 */
function focusAddInput(): void {
    if (!addFormInteractive.value) return;
    addInputElement()?.focus();
}

/** task-1942：空态主行动需要同时滚动并聚焦同一输入，元素查找只保留这一份。 */
function addInputElement(): HTMLInputElement | null {
    return (
        addRowContainer.value?.querySelector<HTMLInputElement>(
            '[data-testid="ws-members-add-input"]',
        ) ?? null
    );
}

defineExpose({ focusAddInput, addInputElement });

const addUsername = ref(""),
    addRole = ref<MemberAssignableRole>("EDITOR"),
    adding = ref(false),
    addError = ref("");

// task-793：角色 combobox 的稳定名称来自**可见的表单标题**，不是当前选中值。
const addRoleLabelId = `ws-members-add-role-label-${useId()}`;
// task-1026 F25：用户名输入此前只有 placeholder，AX 树里是「无名输入框」。
const addUsernameLabelId = `ws-members-add-username-label-${useId()}`;

/**
 * 2026-11-04 用户裁定（v23 + v29）：按 username 寻址，字符规则与注册/主体名同一条
 * （`lib/principalName.ts#usernameError`，≤32）。对**原始输入**判定、不 trim —— CP 会拒掉含空格
 * 的原名，前端静默 trim 只会把「用户以为成功」拖到 CP 的 400。
 */
const addUsernameError = computed(() => usernameError(addUsername.value));

const addUsernameMessage = computed(() => {
    switch (addUsernameError.value) {
        case "required":
            return t("validation.principalNameRequired");
        case "whitespace":
            return t("validation.principalNameWhitespace");
        case "length":
            return t("validation.usernameTooLong");
        case "pattern":
            return t("validation.principalNamePattern");
        default:
            return "";
    }
});

function memberMessage(cause: unknown, fallbackKey: string): string {
    const code = cause instanceof ApiError ? cause.problem.code : "";
    if (code === "USER_NOT_FOUND") return t("workspace.membersUserNotFound");
    if (code === "MEMBER_ALREADY_EXISTS") return t("workspace.membersAlreadyExists");
    if (code === "LAST_OWNER") return t("workspace.membersLastOwner");
    if (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_READ_ONLY") {
        return t("workspace.membersForbidden");
    }
    // task-754：英文后端 detail 只允许作为诊断信息进 logger，不能成为用户主文案。
    return t(fallbackKey);
}

function errorCodeOf(cause: unknown): string {
    return cause instanceof ApiError ? cause.problem.code : "";
}

async function handleAdd() {
    if (!addUsername.value || adding.value || props.readonly) return;
    if (addUsernameError.value) {
        // 前端能判定的非法名不发请求（含前后空格/连字符/数字开头/超 32）：CP 也会 400，
        // 但没必要让用户等一个来回。
        addError.value = addUsernameMessage.value;
        return;
    }
    const username = addUsername.value;
    adding.value = true;
    addError.value = "";
    try {
        await api.addWorkspaceMember(props.workspaceId, { username, role: addRole.value });
        toast.success(t("workspace.membersAdded"));
        addUsername.value = "";
        addRole.value = "EDITOR";
        emit("added");
    } catch (cause) {
        logger.warn("Failed to add workspace member", cause);
        // task-846：可读文案 + 稳定错误码（两个都在，toast 与内联行同一串）。
        const message = withErrorCode(
            memberMessage(cause, "workspace.membersActionFailed"),
            errorCodeOf(cause),
        );
        addError.value = message;
        toast.error(message);
    } finally {
        adding.value = false;
    }
}
</script>

<template>
    <section data-testid="ws-members-panel">
        <!-- BL-344：加人表单**常驻挂载**（无 v-if）；可见性用 `hidden` 类而不是 `v-if`：
             - `readonly === true`（确定只读）⇒ 不可见但留在 DOM；
             - `readonly === undefined`（未知/首帧）⇒ 可见但控件 disabled（未解析 ≠ 只读）。 -->
        <div
            class="border rounded-lg p-3 space-y-2 sm:p-4 sm:space-y-3"
            :class="{ hidden: props.readonly === true }"
            data-testid="ws-members-add"
        >
            <!--
                task-1942 P1-01：390px 下成员页把加人表单提到成员表之前；输入框与提交按钮
                必须同时落进 844 首屏。修前表单 210px 高且被整张表推到 y=1279.5，首屏只能
                看到表尾。这里把同一张表单压成移动两行（输入+添加、角色），桌面仍恢复原
                p-4 / space-y-3 与三段横排，空输入提示紧贴输入，不额外制造第二份控件。
            -->
            <div :id="addRoleLabelId" class="text-sm font-medium">
                {{ t("workspace.membersAddTitle") }}
            </div>
            <!--
                task-1942 P1-01：390 空输入态要让「添加」按钮与必填原因同屏。修前表单标题、
                输入、角色、按钮与提示的顺序使按钮落在首屏之外；移动端把按钮紧跟输入、
                角色移到第二行（桌面仍恢复三段横排）。这是同一份表单的响应式排布，不是第二个表单。
            -->
            <label :id="addUsernameLabelId" class="sr-only">
                {{ t("workspace.membersAddUsernameLabel") }}
            </label>
            <div
                ref="addRowContainer"
                class="grid min-w-0 gap-2 grid-cols-[minmax(0,1fr)_auto] sm:grid-cols-[minmax(0,1fr)_auto_auto]"
            >
                <WorkspaceMemberCandidateCombobox
                    v-model="addUsername"
                    :workspace-id="props.workspaceId"
                    :disabled="!addFormInteractive"
                    :labelled-by="addUsernameLabelId"
                    class="min-w-0"
                />
                <div
                    class="col-span-2 col-start-1 row-start-2 min-w-0 sm:col-span-1 sm:col-start-2 sm:row-start-1"
                    data-testid="ws-members-add-role-slot"
                >
                    <Select v-model="addRole" :disabled="!addFormInteractive">
                        <SelectTrigger
                            class="w-full text-sm border rounded px-2 py-1 bg-background disabled:opacity-50 sm:w-auto"
                            data-testid="ws-members-add-role"
                            :aria-labelledby="addRoleLabelId"
                        >
                            <SelectValue />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="EDITOR">{{
                                t("workspace.membersRoleEditor")
                            }}</SelectItem>
                            <SelectItem value="VIEWER">{{
                                t("workspace.membersRoleViewer")
                            }}</SelectItem>
                        </SelectContent>
                    </Select>
                </div>
                <Button
                    :disabled="!addFormInteractive || adding || !addUsername || !!addUsernameError"
                    class="col-start-2 row-start-1 w-full sm:col-start-3 sm:row-start-1 sm:w-auto"
                    data-testid="ws-members-add-btn"
                    @click="() => void handleAdd()"
                >
                    <LoaderCircle v-if="adding" class="mr-1 inline-block size-3" />
                    {{ adding ? t("workspace.membersAdding") : t("workspace.membersAddSubmit") }}
                </Button>
            </div>
            <!-- 空输入时按钮禁用是「结果」，这里必须给「原因」，不能只留一个坏掉的按钮。 -->
            <p
                v-if="addFormInteractive && !addUsername"
                class="text-xs text-muted-foreground sm:text-sm"
                data-testid="ws-members-add-empty-hint"
            >
                {{ t("workspace.membersAddEmptyHint") }}
            </p>
            <!-- 实时规则提示（v29）：非法名直接禁用提交，不必等一次 CP 400。 -->
            <p
                v-if="addUsername && addUsernameError"
                class="text-sm text-destructive"
                data-testid="ws-members-add-username-error"
            >
                {{ addUsernameMessage }}
            </p>
            <p v-if="addError" class="text-sm text-destructive">{{ addError }}</p>
        </div>
    </section>
</template>
