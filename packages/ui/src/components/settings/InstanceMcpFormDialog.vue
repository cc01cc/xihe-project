<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";

import type { InstanceCredential, InstanceMcpServer } from "../../services/instanceResources";
import { Button } from "../ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../ui/dialog";
import { Input } from "../ui/input";
import { Label } from "../ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { Switch } from "../ui/switch";
import { Textarea } from "../ui/textarea";
import type { InstanceMcpFormPayload } from "./instanceMcpForm";

/** task-1494：注册 / 编辑共用一个表单；名称在编辑态只读（资源身份不可改）。 */

const props = defineProps<{
    open: boolean;
    mode: "create" | "edit";
    initial: InstanceMcpServer | null;
    credentials: InstanceCredential[];
    submitting: boolean;
    error: string | null;
}>();

const emit = defineEmits<{
    "update:open": [boolean];
    save: [InstanceMcpFormPayload];
}>();

const { t } = useI18n();

/** 「不引用凭据」的哨兵值：reka 的 SelectItem 不接受空串（空串 = 清空选中）。 */
const NO_CREDENTIAL = "__none__";

const name = ref("");
const transport = ref("http");
const url = ref("");
const command = ref("");
const argsText = ref("");
const tools = ref("");
const enabled = ref(true);
const credentialId = ref(NO_CREDENTIAL);

watch(
    () => props.open,
    (open) => {
        if (!open) return;
        name.value = props.initial?.name ?? "";
        transport.value = props.initial?.transport ?? "http";
        url.value = props.initial?.url ?? "";
        command.value = props.initial?.command ?? "";
        argsText.value = (props.initial?.args ?? []).join("\n");
        tools.value = (props.initial?.toolAllowlist ?? []).join(", ");
        enabled.value = props.initial?.enabled ?? true;
        credentialId.value = props.initial?.credentialId ?? NO_CREDENTIAL;
    },
    { immediate: true },
);

const canSubmit = computed(
    () =>
        (transport.value === "stdio" ? Boolean(command.value.trim()) : Boolean(url.value.trim())) &&
        (props.mode === "edit" || Boolean(name.value.trim())),
);

function submit(): void {
    if (!canSubmit.value || props.submitting) return;
    const parsedTools = tools.value
        .split(/[,，\s]+/)
        .map((tool) => tool.trim())
        .filter(Boolean);
    const stdio = transport.value === "stdio";
    const parsedArgs = argsText.value
        .split(/\r?\n/)
        .map((arg) => arg.trim())
        .filter(Boolean);
    emit("save", {
        name: name.value.trim(),
        transport: transport.value,
        url: stdio ? "" : url.value.trim(),
        ...(stdio ? { command: command.value.trim(), args: parsedArgs } : {}),
        toolAllowlist: parsedTools,
        enabled: enabled.value,
        ...(credentialId.value === NO_CREDENTIAL
            ? props.mode === "edit"
                ? { credentialId: "" }
                : {}
            : { credentialId: credentialId.value }),
    });
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => emit('update:open', value)">
        <DialogContent width="form" data-testid="instance-mcp-form-dialog">
            <DialogHeader>
                <DialogTitle>
                    {{
                        mode === "create"
                            ? t("settings.instanceResources.mcp.createTitle")
                            : t("settings.instanceResources.mcp.editTitle")
                    }}
                </DialogTitle>
                <DialogDescription>
                    {{
                        mode === "create"
                            ? t("settings.instanceResources.mcp.createBody")
                            : t("settings.instanceResources.mcp.editBody")
                    }}
                </DialogDescription>
            </DialogHeader>
            <div class="space-y-3">
                <div class="space-y-1">
                    <Label for="instance-mcp-name">
                        {{ t("settings.instanceResources.mcp.fieldName") }}
                    </Label>
                    <Input
                        id="instance-mcp-name"
                        v-model="name"
                        data-testid="instance-mcp-form-name"
                        :disabled="mode === 'edit'"
                        :title="t('settings.instanceResources.mcp.nameImmutableHint')"
                        :placeholder="t('settings.instanceResources.mcp.fieldNamePlaceholder')"
                    />
                </div>
                <div class="space-y-1">
                    <Label>{{ t("settings.instanceResources.mcp.fieldTransport") }}</Label>
                    <Select v-model="transport">
                        <SelectTrigger
                            data-testid="instance-mcp-form-transport"
                            class="w-full min-w-0"
                        >
                            <SelectValue class="truncate" />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="http">http</SelectItem>
                            <SelectItem value="sse">sse</SelectItem>
                            <SelectItem value="stdio">stdio</SelectItem>
                        </SelectContent>
                    </Select>
                </div>
                <template v-if="transport === 'stdio'">
                    <div class="space-y-1">
                        <Label for="instance-mcp-command">
                            {{ t("settings.instanceResources.mcp.fieldCommand") }}
                        </Label>
                        <Input
                            id="instance-mcp-command"
                            v-model="command"
                            data-testid="instance-mcp-form-command"
                            :placeholder="
                                t('settings.instanceResources.mcp.fieldCommandPlaceholder')
                            "
                        />
                    </div>
                    <div class="space-y-1">
                        <Label for="instance-mcp-args">
                            {{ t("settings.instanceResources.mcp.fieldArgs") }}
                        </Label>
                        <Textarea
                            id="instance-mcp-args"
                            v-model="argsText"
                            data-testid="instance-mcp-form-args"
                            rows="4"
                            :placeholder="t('settings.instanceResources.mcp.fieldArgsPlaceholder')"
                        />
                        <p class="text-xs text-muted-foreground">
                            {{ t("settings.instanceResources.mcp.fieldArgsHint") }}
                        </p>
                    </div>
                </template>
                <div v-else class="space-y-1">
                    <Label for="instance-mcp-url">
                        {{ t("settings.instanceResources.mcp.fieldUrl") }}
                    </Label>
                    <Input
                        id="instance-mcp-url"
                        v-model="url"
                        data-testid="instance-mcp-form-url"
                        :placeholder="t('settings.instanceResources.mcp.fieldUrlPlaceholder')"
                    />
                </div>
                <div class="space-y-1">
                    <Label for="instance-mcp-tools">
                        {{ t("settings.instanceResources.mcp.fieldTools") }}
                    </Label>
                    <Input
                        id="instance-mcp-tools"
                        v-model="tools"
                        data-testid="instance-mcp-form-tools"
                        :title="t('settings.instanceResources.mcp.fieldToolsHint')"
                        :placeholder="t('settings.instanceResources.mcp.fieldToolsPlaceholder')"
                    />
                </div>
                <div class="space-y-1">
                    <Label>{{ t("settings.instanceResources.mcp.fieldCredential") }}</Label>
                    <Select v-model="credentialId">
                        <SelectTrigger
                            data-testid="instance-mcp-form-credential"
                            class="w-full min-w-0"
                        >
                            <SelectValue class="truncate" />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem :value="NO_CREDENTIAL">
                                {{ t("settings.instanceResources.mcp.credentialNone") }}
                            </SelectItem>
                            <SelectItem
                                v-for="credential in credentials"
                                :key="credential.id"
                                :value="credential.id"
                            >
                                {{ credential.label }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <p class="text-xs text-muted-foreground">
                        {{ t("settings.instanceResources.mcp.credentialHint") }}
                    </p>
                </div>
                <div class="flex items-center gap-2">
                    <Switch
                        id="instance-mcp-enabled"
                        v-model="enabled"
                        data-testid="instance-mcp-form-enabled"
                    />
                    <Label for="instance-mcp-enabled">
                        {{ t("settings.instanceResources.mcp.fieldEnabled") }}
                    </Label>
                </div>
                <p
                    v-if="error"
                    data-testid="instance-mcp-form-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ error }}
                </p>
            </div>
            <DialogFooter>
                <Button
                    variant="outline"
                    data-testid="instance-mcp-form-cancel"
                    @click="emit('update:open', false)"
                >
                    {{ t("settings.instanceResources.cancel") }}
                </Button>
                <Button
                    :disabled="!canSubmit || submitting"
                    data-testid="instance-mcp-form-submit"
                    @click="submit"
                >
                    {{
                        mode === "create"
                            ? t("settings.instanceResources.mcp.createSubmit")
                            : t("settings.instanceResources.mcp.editSubmit")
                    }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
