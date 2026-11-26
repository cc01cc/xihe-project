<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";

import { ApiError } from "../../../composables/api";
import { mappedErrorCopy } from "../../../lib/errorMessages";
import { logger } from "../../../lib/logger";
import {
    normalizeModelWhitelist,
    sameModelWhitelist,
    updateInstanceAgent,
    type InstanceAgent,
    type InstanceAgentUpdateRequest,
} from "../../../services/instanceResources";
import { Button } from "../../ui/button";
import { Checkbox } from "../../ui/checkbox";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../ui/dialog";
import { Label } from "../../ui/label";
import AgentModelBindingFields from "../AgentModelBindingFields.vue";
import { bindingComplete, emptyBinding } from "./binding";

/**
 * 编辑平台智能体的模型意图弹窗（task-1123：从 `InstanceAgentsPanel.vue` 切出）。
 *
 * <p>只改模型意图（契约 PATCH 不收名称/说明），不建会 400 的假入口。名称与说明**仍不在**
 * 这个写面上 ⇒ 编辑弹窗不假装能改名。</p>
 *
 * <p><b>dirty-check（task-431 / cp-1 task-423 c7ace6f42）</b>：列表投影本来就带 `allowedModels`
 * （required，present-but-null）⇒ 比对**规范化后的三态**：`null` 与 `[]` 都归一为「不限制」，
 * 条目按 provider+model 排序去重后逐项比。旧口径「勾了白名单就算改动」会让预填原样保存白写一次
 * PATCH（还多一条审计）。现在：模型意图与白名单**都**没变 ⇒ 不写。</p>
 *
 * <p><b>白名单写法</b>：勾选 = 写新白名单；没勾但存量有白名单（或换了模型）= 显式 null 清掉；
 * 两者都不成立 = 省略该键（保留存量，不静默清数据）。</p>
 */
const props = defineProps<{ agent: InstanceAgent | null }>();

const emit = defineEmits<{
    "update:agent": [agent: InstanceAgent | null];
    updated: [];
}>();

const { t } = useI18n();

const editBinding = ref(emptyBinding());
const editClear = ref(false);
const editError = ref<string | null>(null);
const submitting = ref(false);

/**
 * 选中行变化即预填：白名单勾选态**按存量预填**（此前三态里只有「不限制」被表达，存量白名单看不见）。
 * 字段组件的 intent 预填会保留 restrict（`AgentModelBindingFields`），所以这里先置真值安全。
 */
watch(
    () => props.agent,
    (agent) => {
        if (!agent) return;
        editBinding.value = {
            ...emptyBinding(),
            restrict: normalizeModelWhitelist(agent.allowedModels) !== null,
        };
        editClear.value = false;
        editError.value = null;
        submitting.value = false;
    },
    { immediate: true },
);

/** 编辑载荷：没有可写的改动就回 null（提交禁用）——「不改就不写」，也避开 `minProperties: 1` 的 400。 */
function editPayload(): InstanceAgentUpdateRequest | null {
    const target = props.agent;
    const storedWhitelist = normalizeModelWhitelist(target?.allowedModels ?? null);
    if (editClear.value) {
        // 清除也要「不改就不写」：存量本来就没有意图与白名单时，三个 null 是幂等空写。
        const alreadyEmpty =
            !target?.modelProvider && !target?.modelName && storedWhitelist === null;
        if (alreadyEmpty) return null;
        return { defaultModelProvider: null, defaultModelName: null, allowedModels: null };
    }
    const binding = editBinding.value;
    if (!binding.model || !bindingComplete(binding)) return null;
    const modelChanged =
        binding.provider !== (target?.modelProvider ?? "") ||
        binding.model !== (target?.modelName ?? "");
    const draftWhitelist = binding.restrict
        ? normalizeModelWhitelist([{ provider: binding.provider, model: binding.model }])
        : null;
    const whitelistChanged = !sameModelWhitelist(storedWhitelist, draftWhitelist);
    if (!modelChanged && !whitelistChanged) return null;
    return {
        defaultModelProvider: binding.provider,
        defaultModelName: binding.model,
        ...(binding.restrict
            ? { allowedModels: [{ provider: binding.provider, model: binding.model }] }
            : modelChanged || storedWhitelist !== null
              ? { allowedModels: null }
              : {}),
    };
}

/** 存量白名单照实显示（含多项）：勾选框只能表达「当前所选模型」这一项，存量别 silently 被缩。 */
const storedWhitelistText = computed(() => {
    const stored = normalizeModelWhitelist(props.agent?.allowedModels ?? null);
    if (!stored) return t("settings.instanceResources.agents.currentWhitelistNone");
    return stored.map((entry) => entry.provider + " / " + entry.model).join("、");
});

const canSubmitEdit = computed(() => editPayload() !== null);

async function submitEdit(): Promise<void> {
    const target = props.agent;
    const payload = editPayload();
    if (!target || !payload || submitting.value) return;
    submitting.value = true;
    editError.value = null;
    try {
        await updateInstanceAgent(target.id, payload);
        emit("update:agent", null);
        toast.success(t("settings.instanceResources.agents.updated"));
        emit("updated");
    } catch (cause) {
        // 系统预置（origin=SYSTEM_PRESET）由 CP 回 403 GUARD_MODEL_INTENT_IMMUTABLE ⇒ 本地化点名，
        // 不直显 CP 英文 detail（与凭据/成员面板同口径）。
        const code = cause instanceof ApiError ? cause.problem.code : undefined;
        editError.value =
            code === "GUARD_MODEL_INTENT_IMMUTABLE"
                ? t("settings.instanceResources.agents.presetGuard")
                : (mappedErrorCopy(code) ?? t("settings.instanceResources.actionFailed"));
        logger.warn("Failed to update instance agent model intent", cause);
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <Dialog
        :open="agent !== null"
        @update:open="(open: boolean) => !open && emit('update:agent', null)"
    >
        <DialogContent width="form" data-testid="instance-agents-edit-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("settings.instanceResources.agents.editTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t("settings.instanceResources.agents.editBody") }}
                </DialogDescription>
            </DialogHeader>
            <div class="space-y-3">
                <div class="space-y-1">
                    <Label>{{ t("settings.instanceResources.agents.currentIntent") }}</Label>
                    <p class="text-sm" data-testid="instance-agents-edit-current">
                        <template v-if="agent?.modelName">
                            {{ agent?.modelProvider }} / {{ agent?.modelName }}
                        </template>
                        <template v-else>{{
                            t("settings.instanceResources.agents.currentIntentNone")
                        }}</template>
                    </p>
                    <!-- task-431：存量白名单照实显示，勾选框的预填才有可读的基线。 -->
                    <p
                        class="text-xs text-muted-foreground"
                        data-testid="instance-agents-edit-whitelist"
                    >
                        {{
                            t("settings.instanceResources.agents.currentWhitelist", {
                                value: storedWhitelistText,
                            })
                        }}
                    </p>
                </div>
                <AgentModelBindingFields
                    v-model="editBinding"
                    :intent="
                        agent
                            ? {
                                  provider: agent.modelProvider ?? '',
                                  model: agent.modelName ?? '',
                              }
                            : null
                    "
                    field-prefix="instance-agents-edit-form"
                    hint-prefix="instance-agents-edit-model"
                    :disabled="editClear"
                />
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.instanceResources.agents.editWhitelistHint") }}
                </p>
                <label class="flex items-center gap-2 text-xs">
                    <Checkbox v-model="editClear" data-testid="instance-agents-edit-clear" />
                    {{ t("settings.instanceResources.agents.clearModel") }}
                </label>
                <p
                    v-if="!canSubmitEdit"
                    class="text-xs text-muted-foreground"
                    data-testid="instance-agents-edit-nochange"
                >
                    {{ t("settings.instanceResources.agents.editNoChange") }}
                </p>
                <p
                    v-if="editError"
                    class="text-xs text-destructive"
                    data-testid="instance-agents-edit-error"
                >
                    {{ editError }}
                </p>
            </div>
            <DialogFooter>
                <Button
                    variant="outline"
                    data-testid="instance-agents-edit-cancel"
                    @click="emit('update:agent', null)"
                >
                    {{ t("settings.instanceResources.cancel") }}
                </Button>
                <Button
                    :disabled="!canSubmitEdit || submitting"
                    data-testid="instance-agents-edit-submit"
                    @click="submitEdit"
                >
                    {{ t("settings.instanceResources.agents.editSubmit") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
