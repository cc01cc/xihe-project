<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";

import { ApiError } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { createInstanceAgent } from "../../../services/instanceResources";
import { Button } from "../../ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../ui/dialog";
import { Input } from "../../ui/input";
import { Label } from "../../ui/label";
import AgentModelBindingFields from "../AgentModelBindingFields.vue";
import { bindingComplete, emptyBinding, modelIntentOf } from "./binding";

/**
 * 创建平台智能体弹窗（task-1123：从 `InstanceAgentsPanel.vue` 切出，自持表单状态）。
 *
 * <p><b>task-430 名字契约</b>：openapi `AgentPrincipalCreateRequest.name.pattern`（2026-11-03 裁定）
 * ——字母 / 汉字 / 数字，不能数字开头，不含空格与符号。真 HTTP 实测违者 400
 * `INVALID_NAME_FORMAT` ⇒ 就地提示 + 提交前拦，不让用户白跑一次必 400 的请求；
 * 服务端码仍本地化映射（别的客户端/竞态下仍可能收到）。</p>
 *
 * <p><b>没有 description 框</b>：契约 `AgentPrincipalCreateRequest` 是 `additionalProperties: false`
 * 且白名单只有 name/templateId/roleIds/defaultModel… 与 allowedModels/hooks ⇒ 填说明必 400，不摆会 400 的框。</p>
 */
const props = defineProps<{ open: boolean }>();

const emit = defineEmits<{
    "update:open": [open: boolean];
    created: [];
}>();

const { t } = useI18n();

const formName = ref("");
const createBinding = ref(emptyBinding());
const submitting = ref(false);
const actionError = ref<string | null>(null);

/** 每次打开都重置：关闭再开不带着上一次的草稿与错误。 */
watch(
    () => props.open,
    (open) => {
        if (!open) return;
        formName.value = "";
        createBinding.value = emptyBinding();
        actionError.value = null;
        submitting.value = false;
    },
);

/**
 * 空名字不算「格式错」（那是必填判据）；非空才按契约校验。
 * 规则取自共享校验器 `principal.name`（与 `lib/principalName` 单一实现同源），不在此另写正则。
 */
const nameFormatOk = computed(() => {
    const name = formName.value.trim();
    return !name || validateField("principal.name", name).valid;
});

const canSubmit = computed(
    () =>
        Boolean(formName.value.trim()) &&
        nameFormatOk.value &&
        bindingComplete(createBinding.value),
);

async function submitCreate(): Promise<void> {
    if (!canSubmit.value || submitting.value) return;
    submitting.value = true;
    actionError.value = null;
    try {
        await createInstanceAgent({
            name: formName.value.trim(),
            // 留空 = 不写模型意图，由 CP 沿用平台默认 model-config 偏好解析（不假装选了）。
            ...(createBinding.value.model ? modelIntentOf(createBinding.value) : {}),
        });
        emit("update:open", false);
        toast.success(t("settings.instanceResources.agents.created"));
        emit("created");
    } catch (cause) {
        // task-430：名字格式错要点名判据，不直显通用「操作失败」（用户看不出为什么）。
        const code = cause instanceof ApiError ? cause.problem.code : undefined;
        actionError.value =
            code === "INVALID_NAME_FORMAT"
                ? t("settings.instanceResources.agents.nameInvalid")
                : t("settings.instanceResources.actionFailed");
        logger.warn("Failed to create instance agent", cause);
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <Dialog :open="open" @update:open="(next: boolean) => emit('update:open', next)">
        <DialogContent width="form" data-testid="instance-agents-create-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("settings.instanceResources.agents.createTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t("settings.instanceResources.agents.createBody") }}
                </DialogDescription>
            </DialogHeader>
            <div class="space-y-3">
                <div class="space-y-1">
                    <Label for="instance-agent-name">
                        {{ t("settings.instanceResources.agents.fieldName") }}
                    </Label>
                    <Input
                        id="instance-agent-name"
                        v-model="formName"
                        data-form-field="principal.name"
                        data-testid="instance-agents-form-name"
                        :placeholder="t('settings.instanceResources.agents.fieldNamePlaceholder')"
                    />
                    <!-- task-430：格式提示常驻（不是等 400 才说）；不合契约时就地变红点名。 -->
                    <p
                        class="text-xs"
                        :class="nameFormatOk ? 'text-muted-foreground' : 'text-destructive'"
                        data-testid="instance-agents-form-name-hint"
                    >
                        {{
                            nameFormatOk
                                ? t("settings.instanceResources.agents.nameHint")
                                : t("settings.instanceResources.agents.nameInvalid")
                        }}
                    </p>
                </div>
                <p
                    v-if="actionError"
                    data-testid="instance-agents-action-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ actionError }}
                </p>
                <AgentModelBindingFields v-model="createBinding" />
            </div>
            <DialogFooter>
                <Button
                    variant="outline"
                    data-testid="instance-agents-create-cancel"
                    @click="emit('update:open', false)"
                >
                    {{ t("settings.instanceResources.cancel") }}
                </Button>
                <Button
                    :disabled="!canSubmit || submitting"
                    data-testid="instance-agents-create-submit"
                    @click="submitCreate"
                >
                    {{ t("settings.instanceResources.agents.createSubmit") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
