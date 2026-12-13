<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import Dialog from "@/components/ui/dialog/Dialog.vue";
import DialogContent from "@/components/ui/dialog/DialogContent.vue";
import DialogDescription from "@/components/ui/dialog/DialogDescription.vue";
import DialogFooter from "@/components/ui/dialog/DialogFooter.vue";
import DialogHeader from "@/components/ui/dialog/DialogHeader.vue";
import DialogTitle from "@/components/ui/dialog/DialogTitle.vue";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Textarea } from "@/components/ui/textarea";
import { formatApiType } from "@/lib/apiTypeLabels";
import { validateField } from "@/lib/formValidation";
import type { TemplateDiagnostic } from "@/services/apiRequestTemplates";
import { prettyBody, type TemplateCopyTypeOption, type TemplateRow } from "./templateLibrary";

const props = defineProps<{
    open: boolean;
    source: TemplateRow | null;
    saving: boolean;
    error: string;
    diagnostics: TemplateDiagnostic[];
    /** Explicit API Type choices; the source type is the default/confirmed value. */
    typeOptions?: TemplateCopyTypeOption[];
}>();

const emit = defineEmits<{
    close: [];
    submit: [
        payload: {
            name: string;
            description: string;
            bodySource: string;
            publish: boolean;
            apiTypeId: string;
            apiTypeVersion: number;
            components?: unknown[];
        },
    ];
}>();

const t = useT();
const name = ref("");
const description = ref("");
const bodySource = ref("");
const localError = ref("");
const apiTypeId = ref("");
const apiTypeVersion = ref(0);
const components = ref<unknown[] | undefined>();
const selectedTypeKey = computed(() => `${apiTypeId.value}@${apiTypeVersion.value}`);

/**
 * 三个受控输入全部走共享校验器：名称必填（通用中档）、描述可选（通用中档）、
 * 正文是多行 JSON 文本 ⇒ 必须用 `textarea.*`（`text.*` 的 `noControl()` 会把合法换行判成非法），
 * 长度档取后端大字段的 20000。
 */
const tried = ref(false);
const nameValidation = computed(() =>
    validateField("text.required.medium", name.value, { touched: tried.value }),
);
const descriptionValidation = computed(() =>
    validateField("text.optional.medium", description.value, { touched: tried.value }),
);
const bodySourceValidation = computed(() =>
    validateField("textarea.required.20000", bodySource.value, { touched: tried.value }),
);
const submitDisabled = computed(
    () =>
        nameValidation.value.submitDisabled ||
        descriptionValidation.value.submitDisabled ||
        bodySourceValidation.value.submitDisabled,
);

watch(
    () => [props.open, props.source] as const,
    ([open, source]) => {
        if (!open || !source) return;
        name.value = `${source.name} ${t("resources.modelTemplates.copySuffix")}`.trim();
        description.value =
            source.layer === "instance"
                ? t("resources.modelTemplates.editorCopyDescription")
                : (source.description ?? "");
        bodySource.value = prettyBody(source.bodySource);
        apiTypeId.value = source.apiTypeId;
        apiTypeVersion.value = source.apiTypeVersion;
        components.value = source.components;
        localError.value = "";
    },
    { immediate: true },
);

function selectType(value: string): void {
    const option = (props.typeOptions ?? []).find(
        (candidate) => `${candidate.apiTypeId}@${candidate.apiTypeVersion}` === value,
    );
    if (!option) return;
    apiTypeId.value = option.apiTypeId;
    apiTypeVersion.value = option.apiTypeVersion;
    bodySource.value = prettyBody(option.bodySource);
    components.value = option.components;
}

function submit(publish: boolean): void {
    if (props.saving) return;
    tried.value = true;
    localError.value = "";
    if (submitDisabled.value) {
        // 既有两句具体文案（名称为空 / 正文为空）优先，其余问题用共享规则的同一句文案。
        const primary =
            nameValidation.value.primaryIssue ??
            descriptionValidation.value.primaryIssue ??
            bodySourceValidation.value.primaryIssue;
        localError.value =
            nameValidation.value.primaryIssue?.code === "required"
                ? t("resources.modelTemplates.copyNameRequired")
                : bodySourceValidation.value.primaryIssue?.code === "required"
                  ? t("resources.modelTemplates.copyBodyRequired")
                  : primary
                    ? t(primary.messageKey)
                    : "";
        return;
    }
    emit("submit", {
        name: name.value.trim(),
        description: description.value.trim(),
        bodySource: bodySource.value,
        publish,
        apiTypeId: apiTypeId.value,
        apiTypeVersion: apiTypeVersion.value,
        components: components.value,
    });
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => !value && emit('close')">
        <DialogContent width="config" data-testid="model-template-copy-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("resources.modelTemplates.copyTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t("resources.modelTemplates.copyDescription") }}
                </DialogDescription>
            </DialogHeader>

            <div v-if="source" class="space-y-4">
                <div class="rounded-md border bg-muted/20 px-3 py-2 text-xs">
                    <p class="font-medium">
                        {{
                            t("resources.modelTemplates.copySource", {
                                name: source.name,
                                version: source.version,
                            })
                        }}
                    </p>
                    <p class="mt-0.5 text-muted-foreground">
                        {{
                            formatApiType(
                                source.apiTypeId,
                                source.apiTypeVersion,
                                widenTranslate(t),
                            )
                        }}
                    </p>
                </div>

                <label class="grid gap-1 text-sm">
                    <span>{{ t("resources.modelTemplates.copyTypeLabel") }}</span>
                    <select
                        v-if="(typeOptions ?? []).length > 0"
                        :value="selectedTypeKey"
                        data-testid="model-template-copy-type"
                        class="h-9 rounded-md border bg-background px-2 text-sm"
                        @change="
                            (event: Event) => selectType((event.target as HTMLSelectElement).value)
                        "
                    >
                        <option
                            v-for="option in typeOptions"
                            :key="`${option.apiTypeId}@${option.apiTypeVersion}`"
                            :value="`${option.apiTypeId}@${option.apiTypeVersion}`"
                        >
                            {{
                                formatApiType(
                                    option.apiTypeId,
                                    option.apiTypeVersion,
                                    widenTranslate(t),
                                )
                            }}
                        </option>
                    </select>
                    <span v-else class="text-sm text-muted-foreground">
                        {{ formatApiType(apiTypeId, apiTypeVersion, widenTranslate(t)) }}
                    </span>
                    <span class="text-xs leading-relaxed text-muted-foreground">
                        {{ t("resources.modelTemplates.copyTypeHint") }}
                    </span>
                </label>

                <label class="grid gap-1 text-sm">
                    <span>{{ t("resources.modelTemplates.copyName") }}</span>
                    <Input
                        v-model="name"
                        data-form-field="text.required.medium"
                        data-testid="model-template-copy-name"
                        :placeholder="t('resources.modelTemplates.copyNamePlaceholder')"
                    />
                </label>

                <label class="grid gap-1 text-sm">
                    <span>{{ t("resources.modelTemplates.copyDescriptionLabel") }}</span>
                    <Input
                        v-model="description"
                        data-form-field="text.optional.medium"
                        data-testid="model-template-copy-description"
                    />
                </label>

                <details
                    data-testid="model-template-copy-advanced"
                    class="rounded-md border px-3 py-2 text-xs"
                >
                    <summary class="cursor-pointer select-none font-medium">
                        {{ t("resources.modelTemplates.copyAdvanced") }}
                    </summary>
                    <p class="mt-1 text-muted-foreground">
                        {{ t("resources.modelTemplates.copyAdvancedHint") }}
                    </p>
                    <Textarea
                        v-model="bodySource"
                        data-form-field="textarea.required.20000"
                        data-testid="model-template-copy-body"
                        class="mt-2 min-h-64 font-mono text-[11px]"
                        spellcheck="false"
                    />
                </details>

                <div
                    v-if="diagnostics.length > 0"
                    data-testid="model-template-copy-diagnostics"
                    role="alert"
                    class="space-y-1 rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    <p class="font-medium">
                        {{ t("resources.modelTemplates.copyDiagnostics") }}
                    </p>
                    <p v-for="(item, index) in diagnostics" :key="index">
                        {{ item.code }} · {{ item.path }} · {{ item.message }}
                    </p>
                </div>

                <p
                    v-if="localError || error"
                    data-testid="model-template-copy-error"
                    role="alert"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ localError || error }}
                </p>
            </div>

            <DialogFooter>
                <Button
                    type="button"
                    variant="outline"
                    :disabled="saving"
                    data-testid="model-template-copy-cancel"
                    @click="emit('close')"
                >
                    {{ t("resources.modelTemplates.copyCancel") }}
                </Button>
                <!-- 既有语义：按钮保持可点，点了才在下方给出具体文案（既有用例钉住这条） ⇒ 门控在 submit() 内。 -->
                <Button
                    type="button"
                    variant="outline"
                    :disabled="saving"
                    data-testid="model-template-copy-draft"
                    @click="submit(false)"
                >
                    {{ t("resources.modelTemplates.copySaveDraft") }}
                </Button>
                <Button
                    type="button"
                    :disabled="saving"
                    data-testid="model-template-copy-publish"
                    @click="submit(true)"
                >
                    {{
                        saving
                            ? t("resources.modelTemplates.copySaving")
                            : t("resources.modelTemplates.copySavePublish")
                    }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
