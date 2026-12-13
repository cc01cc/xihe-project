<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { actionClassLabel as actionLabel } from "../../../lib/actionClassLabels";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import {
    api,
    ApiError,
    type ApiWorkspaceMemberPermissionAtom,
    type ApiWorkspaceMemberPermissionView,
    type WorkspaceMemberPrincipalKind,
} from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { Button } from "../../../components/ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";

const props = withDefaults(
    defineProps<{
        open: boolean;
        workspaceId: string;
        principalKind: WorkspaceMemberPrincipalKind;
        principalId: string;
        memberName: string;
        canManage: boolean;
    }>(),
    { memberName: "", canManage: false },
);

const emit = defineEmits<{
    "update:open": [open: boolean];
    saved: [];
}>();

const t = useT();
const view = ref<ApiWorkspaceMemberPermissionView | null>(null);
const loading = ref(false);
const saving = ref(false);
const loadError = ref<ErrorPresentation | null>(null);
const saveError = ref<ErrorPresentation | null>(null);
const defaultEnabled = ref(false);
const selectedKeys = ref<string[]>([]);

/**
 * 「启用工作区默认权限」是可选开关：显式投影 "true"/"false" 走 boolean.required 的类型判据，
 * 只要求「是个布尔」，不引入「必须勾选」的语义（启用与清空都合法）。
 */
const tried = ref(false);
const defaultEnabledValidation = computed(() =>
    validateField("boolean.required", defaultEnabled.value ? "true" : "false", {
        touched: tried.value,
    }),
);

const basePermission = computed(() => view.value?.basePermission ?? []);
const selectedSet = computed(() => new Set(selectedKeys.value));
const sessionPermission = computed(() =>
    defaultEnabled.value
        ? basePermission.value.filter((atom) => selectedSet.value.has(atomKey(atom)))
        : basePermission.value,
);

function atomKey(atom: ApiWorkspaceMemberPermissionAtom): string {
    return `${atom.actionClass}\u0000${atom.resource}`;
}

function permissionErrorMessage(cause: unknown): string {
    const code = cause instanceof ApiError ? cause.problem?.code : "";
    if (code === "WORKSPACE_MEMBER_PERMISSION_EXCEEDS_BASE") {
        return t("workspace.memberPermissionDefaultExceedsBase");
    }
    if (code === "WORKSPACE_MEMBER_PERMISSION_INVALID") {
        return t("workspace.memberPermissionDefaultInvalid");
    }
    return t("workspace.memberPermissionDefaultSaveFailed");
}

function resetDraft(next: ApiWorkspaceMemberPermissionView): void {
    const baseKeys = new Set(next.basePermission.map(atomKey));
    const configuredKeys = (next.workspaceDefault ?? [])
        .map(atomKey)
        .filter((key) => baseKeys.has(key));
    defaultEnabled.value = next.defaultConfigured;
    selectedKeys.value = next.defaultConfigured ? configuredKeys : next.basePermission.map(atomKey);
}

async function load(): Promise<void> {
    if (!props.workspaceId || !props.principalId) return;
    loading.value = true;
    loadError.value = null;
    saveError.value = null;
    try {
        const loaded = await api.getWorkspaceMemberPermissionDefault(
            props.workspaceId,
            props.principalKind,
            props.principalId,
        );
        view.value = loaded;
        resetDraft(loaded);
    } catch (cause) {
        logger.warn("Failed to load member permission default", cause);
        loadError.value = presentCauseError(
            widenTranslate(t),
            cause,
            t("workspace.memberPermissionDefaultLoadFailed"),
        );
    } finally {
        loading.value = false;
    }
}

watch(
    () => [props.open, props.workspaceId, props.principalKind, props.principalId] as const,
    ([open]) => {
        if (open) void load();
    },
    { immediate: true },
);

function toggleAtom(atom: ApiWorkspaceMemberPermissionAtom, checked: boolean): void {
    const key = atomKey(atom);
    const current = new Set(selectedKeys.value);
    if (checked) current.add(key);
    else current.delete(key);
    selectedKeys.value = basePermission.value
        .map(atomKey)
        .filter((candidate) => current.has(candidate));
}

async function save(): Promise<void> {
    tried.value = true;
    if (!props.canManage || saving.value || !view.value) return;
    if (defaultEnabledValidation.value.submitDisabled) return;
    saving.value = true;
    saveError.value = null;
    try {
        if (defaultEnabled.value) {
            await api.updateWorkspaceMemberPermissionDefault(props.workspaceId, {
                principalKind: props.principalKind,
                principalId: props.principalId,
                atoms: sessionPermission.value,
            });
            toast.success(t("workspace.memberPermissionDefaultSaved"));
        } else {
            await api.clearWorkspaceMemberPermissionDefault(
                props.workspaceId,
                props.principalKind,
                props.principalId,
            );
            toast.success(t("workspace.memberPermissionDefaultCleared"));
        }
        emit("saved");
        emit("update:open", false);
    } catch (cause) {
        logger.warn("Failed to save member permission default", cause);
        saveError.value = presentCauseError(
            widenTranslate(t),
            cause,
            permissionErrorMessage(cause),
        );
    } finally {
        saving.value = false;
    }
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => emit('update:open', value)">
        <DialogContent width="config" data-testid="member-permission-defaults-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("workspace.memberPermissionDefaultTitle") }}</DialogTitle>
                <DialogDescription>
                    {{
                        t("workspace.memberPermissionDefaultDesc", {
                            name: memberName || t("workspace.memberPermissionDefaultUnknownMember"),
                        })
                    }}
                </DialogDescription>
            </DialogHeader>

            <div
                v-if="loading"
                class="flex items-center gap-2 text-sm text-muted-foreground"
                data-testid="member-permission-defaults-loading"
            >
                <LoaderCircle class="size-4" aria-hidden="true" />
                {{ t("workspace.memberPermissionDefaultLoading") }}
            </div>

            <div
                v-else-if="loadError"
                class="space-y-2 rounded-md border border-destructive/40 p-3 text-sm"
                data-testid="member-permission-defaults-load-error"
            >
                <p class="text-destructive">{{ loadError.copy }}</p>
                <details v-if="loadError.code || loadError.technicalDetail" class="text-xs">
                    <summary>{{ t("workspace.memberPermissionDefaultTechnicalDetails") }}</summary>
                    <p v-if="loadError.code" class="mt-1 font-mono">{{ loadError.code }}</p>
                    <p
                        v-if="loadError.technicalDetail"
                        class="mt-1 break-all text-muted-foreground"
                    >
                        {{ loadError.technicalDetail }}
                    </p>
                </details>
                <Button
                    variant="outline"
                    size="sm"
                    data-testid="member-permission-defaults-retry"
                    @click="load"
                >
                    {{ t("workspace.memberPermissionDefaultRetry") }}
                </Button>
            </div>

            <div v-else-if="view" class="space-y-4 text-sm">
                <p class="text-xs leading-5 text-muted-foreground">
                    {{ t("workspace.memberPermissionDefaultNotUpperBound") }}
                </p>

                <div class="grid gap-2 sm:grid-cols-3">
                    <div class="rounded-md border p-3">
                        <p class="text-xs text-muted-foreground">
                            {{ t("workspace.memberPermissionDefaultBase") }}
                        </p>
                        <p class="mt-1 text-lg font-semibold">
                            {{
                                t("workspace.memberPermissionDefaultCount", {
                                    count: basePermission.length,
                                })
                            }}
                        </p>
                    </div>
                    <div class="rounded-md border p-3">
                        <p class="text-xs text-muted-foreground">
                            {{ t("workspace.memberPermissionDefaultWorkspaceDefault") }}
                        </p>
                        <p class="mt-1 text-lg font-semibold">
                            {{
                                defaultEnabled
                                    ? t("workspace.memberPermissionDefaultCount", {
                                          count: view.workspaceDefault?.length ?? 0,
                                      })
                                    : t("workspace.memberPermissionDefaultNotConfigured")
                            }}
                        </p>
                    </div>
                    <div class="rounded-md border p-3">
                        <p class="text-xs text-muted-foreground">
                            {{ t("workspace.memberPermissionDefaultSessionPermission") }}
                        </p>
                        <p class="mt-1 text-lg font-semibold">
                            {{
                                t("workspace.memberPermissionDefaultCount", {
                                    count: sessionPermission.length,
                                })
                            }}
                        </p>
                    </div>
                </div>

                <label class="flex items-start gap-2 rounded-md border p-3">
                    <input
                        v-model="defaultEnabled"
                        data-form-field="boolean.required"
                        type="checkbox"
                        class="mt-0.5"
                        :disabled="!canManage"
                        data-testid="member-permission-default-enabled"
                    />
                    <span>
                        <span class="font-medium">{{
                            t("workspace.memberPermissionDefaultEnable")
                        }}</span>
                        <span class="mt-1 block text-xs text-muted-foreground">
                            {{ t("workspace.memberPermissionDefaultEnableHint") }}
                        </span>
                    </span>
                </label>

                <p
                    v-if="defaultEnabledValidation.showError"
                    class="text-sm text-destructive"
                    data-testid="member-permission-default-enabled-error"
                >
                    {{ t(defaultEnabledValidation.primaryIssue!.messageKey) }}
                </p>

                <p
                    v-if="basePermission.length === 0"
                    class="rounded-md border border-dashed p-3 text-muted-foreground"
                    data-testid="member-permission-defaults-empty"
                >
                    {{ t("workspace.memberPermissionDefaultNoBase") }}
                </p>
                <ul v-else class="max-h-72 space-y-1 overflow-y-auto pr-1">
                    <li
                        v-for="atom in basePermission"
                        :key="atomKey(atom)"
                        class="flex min-w-0 items-center gap-2 rounded border px-2 py-1"
                    >
                        <input
                            type="checkbox"
                            :checked="selectedSet.has(atomKey(atom))"
                            :disabled="!canManage || !defaultEnabled"
                            :data-testid="`member-permission-default-${atom.actionClass}-${atom.resource}`"
                            @change="toggleAtom(atom, ($event.target as HTMLInputElement).checked)"
                        />
                        <span class="min-w-0 flex-1 truncate font-mono">
                            {{ actionLabel(atom.actionClass, widenTranslate(t)) }}
                        </span>
                        <span class="max-w-48 truncate text-muted-foreground">
                            {{ atom.resource }}
                        </span>
                    </li>
                </ul>

                <div
                    v-if="saveError"
                    class="space-y-2 rounded-md border border-destructive/40 p-3"
                    data-testid="member-permission-defaults-save-error"
                >
                    <p class="text-destructive">{{ saveError.copy }}</p>
                    <details v-if="saveError.code || saveError.technicalDetail" class="text-xs">
                        <summary>
                            {{ t("workspace.memberPermissionDefaultTechnicalDetails") }}
                        </summary>
                        <p v-if="saveError.code" class="mt-1 font-mono">{{ saveError.code }}</p>
                        <p
                            v-if="saveError.technicalDetail"
                            class="mt-1 break-all text-muted-foreground"
                        >
                            {{ saveError.technicalDetail }}
                        </p>
                    </details>
                </div>
            </div>

            <DialogFooter>
                <Button variant="outline" :disabled="saving" @click="emit('update:open', false)">
                    {{ t("common.cancel") }}
                </Button>
                <Button
                    :disabled="
                        !canManage ||
                        saving ||
                        loading ||
                        !!loadError ||
                        !view ||
                        defaultEnabledValidation.submitDisabled
                    "
                    data-testid="member-permission-defaults-save"
                    @click="save"
                >
                    <LoaderCircle v-if="saving" class="size-3.5" aria-hidden="true" />
                    {{ t("workspace.memberPermissionDefaultSave") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
