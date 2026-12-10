<script setup lang="ts">
import { computed, ref, useId, useTemplateRef } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { api, type ApiWorkspaceMember } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { withErrorCode } from "../../../lib/errorMessages";
import { usernameError } from "../../../lib/principalName";
import { Button } from "../../../components/ui/button";
import WorkspaceMemberCandidateCombobox from "./WorkspaceMemberCandidateCombobox.vue";
import { memberErrorCode, memberMessage, usernameMessage } from "./workspaceMemberErrors";

/**
 * task-1561：本组件只负责加人表单；列表/改角色/移除确认在 WorkspaceMembersView。
 * BL-344：表单永远挂载，undefined = 可见但禁用，true = hidden。
 */
const props = withDefaults(
    defineProps<{
        workspaceId: string;
        /** 三态：`undefined` = 能力未解析（可见但禁用）；`true` = 确定只读（隐藏）。 */
        readonly?: boolean;
    }>(),
    { readonly: undefined },
);

const emit = defineEmits<{ added: [member: ApiWorkspaceMember] }>();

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
    adding = ref(false),
    addError = ref("");

// task-1026 F25：用户名输入需要稳定 label，不能只靠 placeholder。
const addUsernameLabelId = `ws-members-add-username-label-${useId()}`;

/** 2026-11-04 裁定：按 username 寻址，规则同 principalName；对原始输入判定、不 trim。 */
const addUsernameError = computed(() => usernameError(addUsername.value));

const addUsernameMessage = computed(() => {
    return usernameMessage(addUsernameError.value, t);
});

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
        const created = await api.addWorkspaceMember(props.workspaceId, {
            username,
            role: "EDITOR",
        });
        toast.success(t("workspace.membersAdded"));
        addUsername.value = "";
        emit("added", created);
    } catch (cause) {
        logger.warn("Failed to add workspace member", cause);
        // task-846：可读文案 + 稳定错误码（两个都在，toast 与内联行同一串）。
        const message = withErrorCode(
            memberMessage(cause, "workspace.membersActionFailed", t),
            memberErrorCode(cause),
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
        <!-- BL-344：表单常驻挂载；readonly=true 用 hidden，undefined 时可见但禁用。 -->
        <div
            class="border rounded-lg p-3 space-y-2 sm:p-4 sm:space-y-3"
            :class="{ hidden: props.readonly === true }"
            data-testid="ws-members-add"
        >
            <div class="text-sm font-medium">
                {{ t("workspace.membersAddTitle") }}
            </div>
            <label :id="addUsernameLabelId" class="sr-only">
                {{ t("workspace.membersAddUsernameLabel") }}
            </label>
            <div ref="addRowContainer" class="grid min-w-0 gap-2 grid-cols-[minmax(0,1fr)_auto]">
                <WorkspaceMemberCandidateCombobox
                    v-model="addUsername"
                    :workspace-id="props.workspaceId"
                    :disabled="!addFormInteractive"
                    :labelled-by="addUsernameLabelId"
                    class="min-w-0"
                />
                <Button
                    :disabled="!addFormInteractive || adding || !addUsername || !!addUsernameError"
                    class="col-start-2 row-start-1 w-full sm:w-auto"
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
