<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { actionClassLabel as actionLabel } from "../../lib/actionClassLabels";
import { validateField } from "../../lib/formValidation";
import { toast } from "vue-sonner";
import { Lock, RefreshCw, TriangleAlert, Wrench } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { useAuthStore } from "../../stores/auth";
import {
    presentCauseError,
    presentLocalError,
    type ErrorPresentation,
} from "../../lib/errorMessages";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../components/ui/collapsible";
import { usePolicyAdminStore } from "../../stores/policyAdmin";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import type {
    ApprovalPolicyShape,
    PolicyToolFaceQueryScope,
    PolicyToolFaceView,
} from "../../types";
import { BUILTIN_ACTION_CLASSES } from "./toolFaceConstants";

const props = withDefaults(
    defineProps<{
        /** 嵌入 approval-policy 域页时置 true；嵌入态不再输出页级标题与眉标。 */
        embedded?: boolean;
        /** 把视图范围锁死在一个 scope；工作区层页签传 workspace，不传保持原行为。 */
        scopeLock?: PolicyToolFaceQueryScope;
        /** 资源区宿主可换标题；缺省仍是「工具分类」。 */
        titleKey?: string;
        /** 资源区宿主可换说明；缺省仍是设置页原文案。 */
        descriptionKey?: string;
        /** 非编辑者提示；资源区宿主用它说明「只有实例管理员可编辑」。 */
        readOnlyKey?: string;
    }>(),
    {
        embedded: false,
        scopeLock: undefined,
        titleKey: undefined,
        descriptionKey: undefined,
        readOnlyKey: undefined,
    },
);

const t = useT();
const runtimeT = useRuntimeT();
const authStore = useAuthStore();
const policyAdmin = usePolicyAdminStore();

const UNCLASSIFIED = "unclassified";

/** instance scope 用 MANAGE_WORKSPACE_POLICY 动作原子，不用 cap:instance:admin。 */
const scopeOptions = computed<PolicyToolFaceQueryScope[]>(() =>
    props.scopeLock
        ? [props.scopeLock]
        : authStore.canManageWorkspacePolicy
          ? ["workspace", "instance"]
          : ["workspace"],
);
const activeScope = ref<PolicyToolFaceQueryScope>(props.scopeLock ?? "workspace");

const classifyTarget = ref<PolicyToolFaceView | null>(null),
    classifyActionClass = ref(""),
    classifyShape = ref<ApprovalPolicyShape>("opaque"),
    classifyValidation = ref<ErrorPresentation | null>(null);

/** 工具面分类是**写入表单**（`submitClassify` 调 upsert），动作类必填且输入框 `maxlength=64`
 *  ⇒ 通用必填短档（`text.required.short`）。 */
const tried = ref(false);
const actionClassValidation = computed(() =>
    validateField("text.required.short", classifyActionClass.value, { touched: tried.value }),
);

const scopeLabels: Record<PolicyToolFaceQueryScope, string> = {
        workspace: "settings.toolFacesScopeWorkspace",
        instance: "settings.toolFacesScopeInstance",
    },
    sourceLabels: Record<string, string> = {
        builtin: "settings.toolFacesSourceBuiltin",
        instance: "settings.toolFacesSourceInstance",
        workspace: "settings.toolFacesSourceWorkspace",
    },
    shapeLabels: Record<ApprovalPolicyShape, string> = {
        structured: "chat.approvalShapeStructured",
        interpreter: "chat.approvalShapeInterpreter",
        opaque: "chat.approvalShapeOpaque",
    };

/** instance scope 的写面与上面同一个原子（`PolicyController.java:71-83` 的 `upsertFace` 也走 `isAdmin()`）。 */
const canClassify = computed(() =>
        activeScope.value === "instance"
            ? authStore.canManageWorkspacePolicy
            : authStore.canClassifyTools,
    ),
    actionClassSuggestions = computed(() => [...new Set<string>(BUILTIN_ACTION_CLASSES)].sort());

function isUnclassified(face: PolicyToolFaceView): boolean {
    return face.actionClass === UNCLASSIFIED;
}

function canOpenClassifyForm(face: PolicyToolFaceView): boolean {
    // Only unclassified tools need classification. Built-in faces can never be
    // overridden at workspace scope (server-enforced) and this view does not offer
    // re-classifying an already classified face.
    return canClassify.value && isUnclassified(face);
}

/** 工具面页是**诊断面** ⇒ 走统一入口拿「可读文案 + 可选技术详情」（折叠显示）。 */
function errorPresentation(cause: unknown, fallback: string): ErrorPresentation {
    return presentCauseError(widenTranslate(t), cause, fallback);
}

async function selectScope(scope: PolicyToolFaceQueryScope) {
    activeScope.value = scope;
    classifyTarget.value = null;
    classifyValidation.value = null;
    await policyAdmin.loadToolFaces(scope);
}

function openClassify(face: PolicyToolFaceView) {
    classifyTarget.value = face;
    classifyValidation.value = null;
    classifyActionClass.value = isUnclassified(face) ? "" : face.actionClass;
    classifyShape.value = face.shape;
}

function closeClassify() {
    classifyTarget.value = null;
    classifyValidation.value = null;
}

async function submitClassify() {
    const target = classifyTarget.value;
    if (!target) return;
    tried.value = true;
    const actionClass = classifyActionClass.value.trim();
    if (actionClassValidation.value.submitDisabled) {
        classifyValidation.value = presentLocalError(t("settings.toolFacesClassifyRequired"));
        return;
    }
    classifyValidation.value = null;
    try {
        await policyAdmin.classifyTool({
            scope: activeScope.value,
            tool: target.tool,
            actionClass,
            shape: classifyShape.value,
        });
        toast.success(t("settings.toolFacesClassified"));
        closeClassify();
    } catch (cause) {
        toast.error(t("settings.toolFacesClassifyFailed"));
        classifyValidation.value = errorPresentation(cause, t("settings.toolFacesClassifyFailed"));
    }
}

onMounted(async () => {
    // 资源区直达时没有 SettingsDomainView 替本页取权限投影；先取一次再判编辑权。
    await authStore.ensureSelfPermissions();
    await policyAdmin.loadToolFaces(activeScope.value);
});
</script>

<template>
    <div data-testid="tool-faces-view">
        <header class="mb-4 flex flex-wrap items-end justify-between gap-4">
            <div>
                <p
                    v-if="!props.embedded"
                    class="mb-1 text-xs tracking-widest text-muted-foreground"
                >
                    {{ t("settings.eyebrow.policy") }}
                </p>
                <h1
                    data-testid="settings-tool-faces-heading"
                    :class="
                        props.embedded
                            ? 'text-sm font-medium'
                            : 'text-xl font-semibold tracking-tight'
                    "
                >
                    {{ runtimeT(props.titleKey ?? "settings.toolFacesTitle") }}
                </h1>
                <p
                    class="mt-1 text-muted-foreground"
                    :class="props.embedded ? 'text-xs' : 'text-sm'"
                >
                    {{ runtimeT(props.descriptionKey ?? "settings.toolFacesDesc") }}
                </p>
            </div>
            <div class="flex flex-wrap items-center gap-2">
                <div
                    v-if="scopeOptions.length > 1"
                    class="flex flex-wrap gap-1"
                    role="group"
                    :aria-label="t('settings.toolFacesScope')"
                >
                    <button
                        v-for="scope in scopeOptions"
                        :key="scope"
                        type="button"
                        :data-testid="`settings-tool-faces-scope-${scope}`"
                        class="min-h-10 rounded-lg border px-3 py-2 text-sm transition focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :class="
                            activeScope === scope
                                ? 'border-primary bg-primary/10 font-medium'
                                : 'border-transparent hover:bg-accent'
                        "
                        :aria-pressed="activeScope === scope"
                        @click="selectScope(scope)"
                    >
                        {{ runtimeT(scopeLabels[scope]) }}
                    </button>
                </div>
                <button
                    type="button"
                    data-testid="settings-tool-faces-refresh"
                    class="inline-flex min-h-10 items-center gap-2 rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :disabled="policyAdmin.toolFacesLoading"
                    @click="policyAdmin.loadToolFaces(activeScope)"
                >
                    <LoaderCircle
                        v-if="policyAdmin.toolFacesLoading"
                        :icon="RefreshCw"
                        class="size-4"
                        aria-hidden="true"
                    />
                    <RefreshCw v-else class="size-4" aria-hidden="true" />
                    {{ t("settings.policyRefresh") }}
                </button>
            </div>
        </header>

        <p
            data-testid="settings-tool-faces-note"
            class="mb-4 rounded-lg border border-border bg-muted/20 p-3 text-sm text-muted-foreground"
        >
            {{ t("settings.toolFacesUnclassifiedNote") }}
        </p>

        <div
            v-if="!canClassify"
            data-testid="settings-tool-faces-forbidden"
            class="mb-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
            role="status"
        >
            {{ runtimeT(props.readOnlyKey ?? "settings.toolFacesForbidden") }}
        </div>
        <!--
            本卡是**诊断面**（设置页里持久在屏的错误条）：码单独给出且**可选可复制**
            （class="select-all"），原始 detail 收进 vendor Collapsible（默认折叠、为空不渲染空壳）。
            copy 的兜底不能只说「请联系管理员并提供错误码」—— 那要求用户出示一个界面没给的码。
            重试不另加按钮：页头已有 `settings-tool-faces-refresh`（同一个 `loadToolFaces(activeScope)`），
            再加一个等于两个入口做一件事。store 侧的 `toolFacesError` 是整份 `ErrorPresentation`
            （与 `features/workspace/stores/scheduledTasks.ts:78` 一致）。
        -->
        <div v-if="policyAdmin.toolFacesError" class="mb-4 space-y-1">
            <p
                data-testid="settings-tool-faces-error"
                class="text-sm text-destructive"
                role="alert"
            >
                {{ policyAdmin.toolFacesError.copy }}
            </p>
            <p
                v-if="policyAdmin.toolFacesError.code"
                data-testid="settings-tool-faces-error-code"
                class="text-xs text-muted-foreground"
            >
                {{ t("errors.errorCodeLabel") }}
                <code
                    class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                    data-testid="settings-tool-faces-error-code-value"
                    >{{ policyAdmin.toolFacesError.code }}</code
                >
            </p>
            <Collapsible v-if="policyAdmin.toolFacesError.technicalDetail">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        data-testid="settings-tool-faces-error-detail-toggle"
                        class="mt-1 text-xs text-muted-foreground underline underline-offset-2"
                    >
                        {{ t("errors.technicalDetail") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <pre
                        data-testid="settings-tool-faces-error-detail-body"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        >{{ policyAdmin.toolFacesError.technicalDetail }}</pre>
                </CollapsibleContent>
            </Collapsible>
        </div>

        <SettingsSectionCard
            aria-labelledby="tool-faces-heading"
            :title="t('settings.toolFacesTitle')"
            :heading-level="2"
            title-id="tool-faces-heading"
            :padded="false"
        >
            <p v-if="policyAdmin.toolFacesLoading" class="p-4 text-sm text-muted-foreground">
                {{ t("common.loading") }}
            </p>
            <p
                v-else-if="policyAdmin.toolFaces.length === 0"
                data-testid="settings-tool-faces-empty"
                class="p-8 text-center text-sm text-muted-foreground"
            >
                {{ t("settings.toolFacesEmpty") }}
            </p>
            <ul v-else data-testid="settings-tool-faces-list" class="divide-y divide-border">
                <li
                    v-for="face in policyAdmin.toolFaces"
                    :key="`${face.scope}-${face.tool}`"
                    :data-testid="`settings-tool-face-${face.tool}`"
                    class="px-4 py-3"
                    :class="
                        isUnclassified(face) ? 'border-l-4 border-l-amber-500 bg-amber-500/5' : ''
                    "
                >
                    <div class="flex flex-wrap items-start justify-between gap-3">
                        <div class="min-w-0 flex-1 space-y-1">
                            <div class="flex flex-wrap items-center gap-2">
                                <Wrench
                                    class="size-4 shrink-0 text-muted-foreground"
                                    aria-hidden="true"
                                />
                                <span class="font-mono text-sm break-all">{{ face.tool }}</span>
                                <span
                                    :data-testid="`settings-tool-face-source-${face.tool}`"
                                    class="rounded-full border border-border bg-muted/40 px-2 py-0.5 text-xs"
                                >
                                    {{ runtimeT(sourceLabels[face.scope] ?? face.scope) }}
                                </span>
                                <span
                                    v-if="face.id === null"
                                    class="inline-flex items-center gap-1 rounded-full border border-border px-2 py-0.5 text-xs text-muted-foreground"
                                    :title="t('settings.toolFacesBuiltinProtected')"
                                >
                                    <Lock class="size-3" aria-hidden="true" />
                                    {{ t("settings.toolFacesSourceBuiltin") }}
                                </span>
                            </div>
                            <div
                                class="flex flex-wrap gap-x-4 gap-y-1 text-xs text-muted-foreground"
                            >
                                <span :data-testid="`settings-tool-face-action-class-${face.tool}`">
                                    {{ t("settings.toolFacesActionClass") }}:
                                    <span>{{
                                        actionLabel(face.actionClass, widenTranslate(t))
                                    }}</span>
                                </span>
                                <span :data-testid="`settings-tool-face-shape-${face.tool}`">
                                    {{ t("settings.toolFacesShape") }}:
                                    {{ runtimeT(shapeLabels[face.shape]) }}
                                </span>
                            </div>
                            <p
                                v-if="isUnclassified(face)"
                                :data-testid="`settings-tool-face-unclassified-${face.tool}`"
                                class="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-xs"
                                role="status"
                            >
                                <TriangleAlert
                                    class="mt-0.5 size-3.5 shrink-0"
                                    aria-hidden="true"
                                />
                                <span>{{ t("settings.toolFacesUnclassified") }}</span>
                            </p>
                        </div>
                        <button
                            v-if="canOpenClassifyForm(face)"
                            type="button"
                            :data-testid="`settings-tool-face-classify-${face.tool}`"
                            class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            @click="openClassify(face)"
                        >
                            {{ t("settings.toolFacesClassify") }}
                        </button>
                    </div>

                    <SettingsSectionCard
                        v-if="classifyTarget?.tool === face.tool"
                        variant="nested"
                        class="mt-3"
                        :title="t('settings.toolFacesClassifyTitle')"
                        :heading-level="3"
                        body-class="space-y-3"
                    >
                        <form
                            :data-testid="`settings-tool-face-classify-form-${face.tool}`"
                            class="space-y-3"
                            @submit.prevent="submitClassify"
                        >
                            <div class="grid gap-3 sm:grid-cols-2">
                                <div class="space-y-1.5">
                                    <label
                                        :for="`tool-face-action-class-${face.tool}`"
                                        class="text-sm font-medium"
                                    >
                                        {{ t("settings.toolFacesActionClass") }}
                                    </label>
                                    <input
                                        :id="`tool-face-action-class-${face.tool}`"
                                        v-model="classifyActionClass"
                                        :data-testid="`settings-tool-face-classify-action-class-${face.tool}`"
                                        data-form-field="text.required.short"
                                        type="text"
                                        list="tool-face-action-class-suggestions"
                                        autocomplete="off"
                                        maxlength="64"
                                        class="w-full rounded-lg border bg-background px-3 py-2 font-mono text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                                        :disabled="policyAdmin.classifyingTool"
                                    />
                                    <p
                                        v-if="actionClassValidation.showError"
                                        class="text-xs text-destructive"
                                    >
                                        {{ t(actionClassValidation.primaryIssue!.messageKey) }}
                                    </p>
                                </div>
                                <div class="space-y-1.5">
                                    <label
                                        :for="`tool-face-shape-${face.tool}`"
                                        class="text-sm font-medium"
                                    >
                                        {{ t("settings.toolFacesShape") }}
                                    </label>
                                    <Select
                                        :model-value="classifyShape"
                                        :disabled="policyAdmin.classifyingTool"
                                        @update:model-value="
                                            (value) =>
                                                (classifyShape = String(
                                                    value,
                                                ) as ApprovalPolicyShape)
                                        "
                                    >
                                        <SelectTrigger
                                            :id="`tool-face-shape-${face.tool}`"
                                            :data-testid="`settings-tool-face-classify-shape-${face.tool}`"
                                            class="w-full rounded-lg border bg-background px-3 py-2 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                                        >
                                            <SelectValue />
                                        </SelectTrigger>
                                        <SelectContent>
                                            <SelectItem value="structured">{{
                                                t("chat.approvalShapeStructured")
                                            }}</SelectItem>
                                            <SelectItem value="interpreter">{{
                                                t("chat.approvalShapeInterpreter")
                                            }}</SelectItem>
                                            <SelectItem value="opaque">{{
                                                t("chat.approvalShapeOpaque")
                                            }}</SelectItem>
                                        </SelectContent>
                                    </Select>
                                </div>
                            </div>
                            <p class="text-xs text-muted-foreground">
                                {{ t("settings.toolFacesForbidden") }}
                            </p>
                            <div v-if="classifyValidation" class="space-y-1">
                                <p
                                    :data-testid="`settings-tool-face-classify-validation-${face.tool}`"
                                    class="text-sm text-destructive"
                                    role="alert"
                                >
                                    {{ classifyValidation.copy }}
                                </p>
                                <Collapsible v-if="classifyValidation.technicalDetail">
                                    <CollapsibleTrigger as-child>
                                        <button
                                            type="button"
                                            data-testid="settings-tool-face-classify-validation-detail-toggle"
                                            class="mt-1 text-xs text-muted-foreground underline underline-offset-2"
                                        >
                                            {{ t("errors.technicalDetail") }}
                                        </button>
                                    </CollapsibleTrigger>
                                    <CollapsibleContent>
                                        <pre
                                            data-testid="settings-tool-face-classify-validation-detail-body"
                                            class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                                            >{{ classifyValidation.technicalDetail }}</pre>
                                    </CollapsibleContent>
                                </Collapsible>
                            </div>
                            <div class="flex flex-wrap justify-end gap-2">
                                <button
                                    type="button"
                                    :data-testid="`settings-tool-face-classify-cancel-${face.tool}`"
                                    class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                    :disabled="policyAdmin.classifyingTool"
                                    @click="closeClassify"
                                >
                                    {{ t("settings.toolFacesClassifyCancel") }}
                                </button>
                                <button
                                    type="submit"
                                    :data-testid="`settings-tool-face-classify-submit-${face.tool}`"
                                    class="inline-flex min-h-10 items-center justify-center rounded-lg bg-primary px-3 py-2 text-sm font-medium text-primary-foreground transition hover:opacity-90 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                                    :disabled="
                                        policyAdmin.classifyingTool ||
                                        actionClassValidation.submitDisabled
                                    "
                                >
                                    <LoaderCircle
                                        v-if="policyAdmin.classifyingTool"
                                        class="mr-1.5 size-4"
                                        aria-hidden="true"
                                    />
                                    {{ t("settings.toolFacesClassifySubmit") }}
                                </button>
                            </div>
                        </form>
                    </SettingsSectionCard>
                </li>
            </ul>
            <datalist id="tool-face-action-class-suggestions">
                <option v-for="item in actionClassSuggestions" :key="item" :value="item" />
            </datalist>
        </SettingsSectionCard>
    </div>
</template>
