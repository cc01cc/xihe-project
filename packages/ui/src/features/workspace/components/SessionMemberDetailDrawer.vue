<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { actionClassLabel as actionLabel } from "../../../lib/actionClassLabels";
import { toast } from "vue-sonner";
import { Settings2 } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { ApiError, api, type ApiWorkspaceMemberPermissionView } from "../../../composables/api";
import { readTabWorkspaceId } from "../../../lib/workspaceContext";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { useAuthStore } from "../../../stores/auth";
import { Button } from "../../../components/ui/button";
import Sheet from "../../../components/ui/sheet/Sheet.vue";
import SheetContent from "../../../components/ui/sheet/SheetContent.vue";
import SheetDescription from "../../../components/ui/sheet/SheetDescription.vue";
import SheetFooter from "../../../components/ui/sheet/SheetFooter.vue";
import SheetHeader from "../../../components/ui/sheet/SheetHeader.vue";
import SheetTitle from "../../../components/ui/sheet/SheetTitle.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import type {
    ParticipantPermissionAtom,
    ParticipantRespondPolicy,
    ParticipantWakePolicy,
    SessionParticipantRole,
    SessionParticipantView,
} from "../../../types/participant";
import { participantDisplayName } from "./participantInitials";

const props = withDefaults(
    defineProps<{
        open: boolean;
        sessionId: string | null;
        participant: SessionParticipantView | null;
        canManage: boolean;
    }>(),
    { sessionId: null, participant: null, canManage: false },
);

const emit = defineEmits<{
    "update:open": [open: boolean];
    changed: [participantId: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();
const authStore = useAuthStore();

const DELIVERY_TOKENS = ["to", "cc", "mention_only"] as const;
const ROLE_LABEL_KEYS: Record<SessionParticipantRole, string> = {
    OWNER: "workspace.participantRoleOwner",
    MEMBER: "workspace.participantRoleMember",
    GUARD: "workspace.participantRoleGuardBuiltin",
};
const DELIVERY_LABEL_KEYS: Record<(typeof DELIVERY_TOKENS)[number], string> = {
    to: "sessionSettings.memberDeliveryTo",
    cc: "sessionSettings.memberDeliveryCc",
    mention_only: "sessionSettings.memberDeliveryMentionOnly",
};

const saving = ref(false);
const resetting = ref(false);
const error = ref("");
const workspaceDefault = ref<ApiWorkspaceMemberPermissionView | null>(null);
const workspaceDefaultState = ref<"idle" | "loading" | "ready" | "failed">("idle");
const permissionMode = ref<"inherit" | "custom">("inherit");
const selectedKeys = ref<string[]>([]);
const wakePolicy = ref<ParticipantWakePolicy>("MENTION");
const respondPolicy = ref<ParticipantRespondPolicy>("WHEN_MENTIONED");
const deliveryDefaults = ref<string[]>([]);
/**
 * Delivery defaults are changed only by an explicit member setting. A save that only tweaks
 * wake/respond policy must not rewrite this participant's TO/CC flags as a side effect.
 */
/** 两个策略下拉都是必选枚举：走通用 `select.required`（非空即合法，取值域由 CP 契约限定）。 */
const tried = ref(false);
const wakePolicyValidation = computed(() =>
    validateField("select.required", wakePolicy.value, { touched: tried.value }),
);
const respondPolicyValidation = computed(() =>
    validateField("select.required", respondPolicy.value, { touched: tried.value }),
);

const deliveryTouched = ref(false);

const basePermission = computed(() => props.participant?.basePermission ?? []);
const displayName = computed(() =>
    participantDisplayName(
        props.participant?.displayName?.trim() ?? "",
        t("workspace.participantUnknownName"),
    ),
);
const roleLabel = computed(() =>
    props.participant ? runtimeT(ROLE_LABEL_KEYS[props.participant.role]) : "",
);
const workspaceId = computed(() => readTabWorkspaceId() ?? authStore.workspace?.id ?? "");
const workspaceConfigTarget = computed(() =>
    workspaceId.value
        ? { name: "workspace-members", params: { workspaceId: workspaceId.value } }
        : { name: "org-members" },
);
const effectivePermission = computed(() => {
    if (permissionMode.value === "inherit") return basePermission.value;
    const selected = new Set(selectedKeys.value);
    return basePermission.value.filter((atom) => selected.has(atomKey(atom)));
});
const sourceLabel = computed(() => {
    if (props.participant?.principalKind === "HUMAN") {
        return t("sessionSettings.memberPermissionSourceWorkspaceRole");
    }
    return props.participant?.source === "personal"
        ? t("sessionSettings.memberPermissionSourceAgentPersonal")
        : t("sessionSettings.memberPermissionSourceAgentWorkspace");
});

function atomKey(atom: ParticipantPermissionAtom): string {
    return `${atom.actionClass}\u0000${atom.resource}`;
}

function resetDraft(): void {
    const participant = props.participant;
    error.value = "";
    if (!participant) return;
    const baseKeys = (participant.basePermission ?? []).map(atomKey);
    const stored = participant.sessionPermission;
    permissionMode.value = stored == null ? "inherit" : "custom";
    selectedKeys.value =
        stored == null
            ? [...baseKeys]
            : stored.map(atomKey).filter((key) => baseKeys.includes(key));
    wakePolicy.value = participant.wakePolicy;
    respondPolicy.value = participant.respondPolicy;
    deliveryDefaults.value = [...(participant.deliveryDefaults ?? [])];
    deliveryTouched.value = false;
}

async function loadWorkspaceDefault(): Promise<void> {
    const participant = props.participant;
    if (!participant || !workspaceId.value) {
        workspaceDefault.value = null;
        workspaceDefaultState.value = "idle";
        return;
    }
    workspaceDefaultState.value = "loading";
    try {
        workspaceDefault.value = await api.getWorkspaceMemberPermissionDefault(
            workspaceId.value,
            participant.principalKind,
            participant.principalId,
        );
        workspaceDefaultState.value = "ready";
    } catch (cause) {
        // The session permission editor remains usable; the reset action reports its own error.
        logger.warn("Failed to load workspace member permission default", cause);
        workspaceDefault.value = null;
        workspaceDefaultState.value = "failed";
    }
}

watch(
    () => [props.open, props.participant?.participantId, props.participant] as const,
    ([open]) => {
        if (open) {
            resetDraft();
            void loadWorkspaceDefault();
        }
    },
    { immediate: true },
);

function toggleAtom(atom: ParticipantPermissionAtom, checked: boolean): void {
    const key = atomKey(atom);
    const current = new Set(selectedKeys.value);
    if (checked) current.add(key);
    else current.delete(key);
    selectedKeys.value = [...current];
    permissionMode.value = "custom";
}

function toggleDelivery(token: string, checked: boolean): void {
    const current = new Set(deliveryDefaults.value);
    if (checked) current.add(token);
    else current.delete(token);
    deliveryDefaults.value = DELIVERY_TOKENS.filter((item) => current.has(item));
    deliveryTouched.value = true;
}

function permissionErrorMessage(cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem?.code === "PARTICIPANT_SESSION_PERMISSION_EXCEEDS_BASE") {
            return t("sessionSettings.memberPermissionExceedsBase");
        }
        if (cause.problem?.code === "PARTICIPANT_INVALID_SESSION_PERMISSION") {
            return t("sessionSettings.memberPermissionInvalid");
        }
    }
    return cause instanceof Error ? cause.message : String(cause);
}

async function save(): Promise<void> {
    tried.value = true;
    const participant = props.participant;
    if (!props.sessionId || !participant || !props.canManage || saving.value) return;
    if (wakePolicyValidation.value.submitDisabled || respondPolicyValidation.value.submitDisabled)
        return;
    saving.value = true;
    error.value = "";
    try {
        await api.updateSessionParticipant(props.sessionId, participant.participantId, {
            wakePolicy: wakePolicy.value,
            respondPolicy: respondPolicy.value,
            ...(deliveryTouched.value ? { deliveryDefaults: deliveryDefaults.value } : {}),
            sessionPermission:
                permissionMode.value === "inherit" ? null : effectivePermission.value,
        });
        toast.success(t("sessionSettings.memberPermissionSaved"));
        emit("changed", participant.participantId);
        emit("update:open", false);
    } catch (cause) {
        error.value = permissionErrorMessage(cause);
    } finally {
        saving.value = false;
    }
}

async function resetToWorkspaceDefault(): Promise<void> {
    const participant = props.participant;
    if (!props.sessionId || !participant || !props.canManage || resetting.value) return;
    resetting.value = true;
    error.value = "";
    try {
        const defaults = await api.getWorkspaceMemberPermissionDefault(
            workspaceId.value,
            participant.principalKind,
            participant.principalId,
        );
        await api.updateSessionParticipant(props.sessionId, participant.participantId, {
            sessionPermission: defaults.defaultConfigured ? defaults.sessionPermission : null,
        });
        toast.success(t("sessionSettings.memberPermissionResetSaved"));
        emit("changed", participant.participantId);
        emit("update:open", false);
    } catch (cause) {
        error.value = permissionErrorMessage(cause);
    } finally {
        resetting.value = false;
    }
}
</script>

<template>
    <Sheet :open="open" @update:open="emit('update:open', $event)">
        <SheetContent
            side="right"
            width="config"
            class="flex flex-col gap-0 p-0"
            data-testid="session-member-detail-drawer"
            :aria-label="t('sessionSettings.memberDetailTitle')"
        >
            <SheetHeader class="border-b px-4 py-3">
                <SheetTitle class="text-sm font-semibold">
                    {{ t("sessionSettings.memberDetailTitle") }}
                </SheetTitle>
                <SheetDescription class="text-xs text-muted-foreground">
                    {{ displayName }}
                </SheetDescription>
            </SheetHeader>

            <div
                v-if="participant"
                class="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 py-3 text-xs"
            >
                <section class="space-y-1" data-testid="session-member-detail-identity">
                    <p>
                        <span class="text-muted-foreground">{{
                            t("sessionSettings.memberDetailKind")
                        }}</span>
                        {{
                            t(
                                participant.principalKind === "AGENT"
                                    ? "workspace.participantKindAgent"
                                    : "workspace.participantKindHuman",
                            )
                        }}
                    </p>
                    <p>
                        <span class="text-muted-foreground">{{
                            t("sessionSettings.memberDetailRole")
                        }}</span>
                        {{ roleLabel }}
                    </p>
                    <p>
                        <span class="text-muted-foreground">{{
                            t("sessionSettings.memberDetailSource")
                        }}</span>
                        {{ sourceLabel }}
                    </p>
                    <p v-if="participant.defaultModelProvider || participant.defaultModelName">
                        <span class="text-muted-foreground">{{
                            t("sessionSettings.memberDetailModelIntent")
                        }}</span>
                        {{ participant.defaultModelProvider ?? "—" }} /
                        {{ participant.defaultModelName ?? "—" }}
                    </p>
                    <p v-if="participant.readCursor">
                        <span class="text-muted-foreground">{{
                            t("sessionSettings.memberDetailReadCursor")
                        }}</span>
                        {{ participant.readCursor.lastReadEventSeq }} · @{{
                            participant.readCursor.mentionCount
                        }}
                    </p>
                </section>

                <section class="space-y-2 border-t pt-3" data-testid="session-member-detail-policy">
                    <h3 class="text-xs font-semibold">
                        {{ t("sessionSettings.memberDetailPolicyTitle") }}
                    </h3>
                    <label class="flex items-center justify-between gap-3">
                        <span>{{ t("workspace.participantWakeLabel") }}</span>
                        <Select
                            v-model="wakePolicy"
                            data-form-field="select.required"
                            :disabled="!canManage || saving"
                        >
                            <SelectTrigger class="h-7 w-40 text-xs">
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="ALL_MESSAGES">{{
                                    t("workspace.participantWakeAllMessages")
                                }}</SelectItem>
                                <SelectItem value="MENTION">{{
                                    t("workspace.participantWakeMention")
                                }}</SelectItem>
                            </SelectContent>
                        </Select>
                    </label>
                    <label class="flex items-center justify-between gap-3">
                        <span>{{ t("workspace.participantRespondLabel") }}</span>
                        <Select
                            v-model="respondPolicy"
                            data-form-field="select.required"
                            :disabled="!canManage || saving"
                        >
                            <SelectTrigger class="h-7 w-40 text-xs">
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="ALWAYS">{{
                                    t("workspace.participantRespondAlways")
                                }}</SelectItem>
                                <SelectItem value="WHEN_MENTIONED">{{
                                    t("workspace.participantRespondWhenMentioned")
                                }}</SelectItem>
                                <SelectItem value="JUDGE">{{
                                    t("workspace.participantRespondJudge")
                                }}</SelectItem>
                                <SelectItem value="MUTED">{{
                                    t("workspace.participantRespondMuted")
                                }}</SelectItem>
                            </SelectContent>
                        </Select>
                    </label>
                    <p
                        v-if="wakePolicyValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="session-member-wake-policy-error"
                    >
                        {{ t(wakePolicyValidation.primaryIssue!.messageKey) }}
                    </p>
                    <p
                        v-if="respondPolicyValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="session-member-respond-policy-error"
                    >
                        {{ t(respondPolicyValidation.primaryIssue!.messageKey) }}
                    </p>
                    <div class="flex flex-wrap items-center gap-3">
                        <span>{{ t("sessionSettings.memberDeliveryTitle") }}</span>
                        <label
                            v-for="token in DELIVERY_TOKENS"
                            :key="token"
                            class="inline-flex items-center gap-1"
                        >
                            <input
                                type="checkbox"
                                :checked="deliveryDefaults.includes(token)"
                                :disabled="!canManage || saving"
                                :data-testid="`session-member-delivery-${token}`"
                                @change="
                                    toggleDelivery(
                                        token,
                                        ($event.target as HTMLInputElement).checked,
                                    )
                                "
                            />
                            <span>{{ runtimeT(DELIVERY_LABEL_KEYS[token]) }}</span>
                        </label>
                    </div>
                    <p
                        class="text-muted-foreground"
                        data-testid="session-member-delivery-scope-hint"
                    >
                        {{ t("sessionSettings.memberDeliveryScopeHint") }}
                    </p>
                </section>

                <section
                    class="space-y-2 border-t pt-3"
                    data-testid="session-member-detail-permission"
                >
                    <div class="flex items-start justify-between gap-3">
                        <div>
                            <h3 class="text-xs font-semibold">
                                {{ t("sessionSettings.memberPermissionTitle") }}
                            </h3>
                            <p class="mt-1 text-muted-foreground">
                                {{
                                    t("sessionSettings.memberPermissionSource", {
                                        source: sourceLabel,
                                    })
                                }}
                            </p>
                        </div>
                        <router-link
                            :to="workspaceConfigTarget"
                            class="inline-flex shrink-0 items-center gap-1 underline"
                            data-testid="session-member-detail-workspace-config"
                        >
                            <Settings2 class="size-3" aria-hidden="true" />
                            {{ t("sessionSettings.memberPermissionWorkspaceConfig") }}
                        </router-link>
                    </div>

                    <div class="flex flex-wrap gap-2">
                        <Button
                            size="sm"
                            :variant="permissionMode === 'inherit' ? 'default' : 'outline'"
                            :disabled="!canManage || saving"
                            data-testid="session-member-permission-inherit"
                            @click="permissionMode = 'inherit'"
                        >
                            {{ t("sessionSettings.memberPermissionInherit") }}
                        </Button>
                        <Button
                            size="sm"
                            :variant="permissionMode === 'custom' ? 'default' : 'outline'"
                            :disabled="!canManage || saving"
                            data-testid="session-member-permission-custom"
                            @click="
                                permissionMode = 'custom';
                                selectedKeys = basePermission.map(atomKey);
                            "
                        >
                            {{ t("sessionSettings.memberPermissionCustom") }}
                        </Button>
                        <Button
                            size="sm"
                            variant="outline"
                            :disabled="!canManage || saving || resetting"
                            data-testid="session-member-permission-reset-default"
                            @click="() => void resetToWorkspaceDefault()"
                        >
                            {{ t("sessionSettings.memberPermissionResetWorkspaceDefault") }}
                        </Button>
                    </div>

                    <p
                        class="text-muted-foreground"
                        data-testid="session-member-permission-workspace-default"
                    >
                        <template v-if="workspaceDefaultState === 'loading'">
                            {{ t("sessionSettings.memberPermissionWorkspaceDefaultLoading") }}
                        </template>
                        <template v-else-if="workspaceDefaultState === 'failed'">
                            {{ t("sessionSettings.memberPermissionWorkspaceDefaultLoadFailed") }}
                        </template>
                        <template v-else-if="workspaceDefault?.defaultConfigured">
                            {{
                                t("sessionSettings.memberPermissionWorkspaceDefault", {
                                    count: workspaceDefault.workspaceDefault?.length ?? 0,
                                })
                            }}
                        </template>
                        <template v-else>
                            {{ t("sessionSettings.memberPermissionWorkspaceDefaultUnset") }}
                        </template>
                    </p>

                    <p
                        v-if="basePermission.length === 0"
                        class="text-muted-foreground"
                        data-testid="session-member-permission-empty"
                    >
                        {{ t("sessionSettings.memberPermissionBaseEmpty") }}
                    </p>
                    <ul v-else class="space-y-1">
                        <li
                            v-for="atom in basePermission"
                            :key="atomKey(atom)"
                            class="flex min-w-0 items-center gap-2 rounded border px-2 py-1"
                        >
                            <input
                                type="checkbox"
                                :checked="
                                    permissionMode === 'inherit' ||
                                    selectedKeys.includes(atomKey(atom))
                                "
                                :disabled="!canManage || saving || permissionMode === 'inherit'"
                                :data-testid="`session-member-permission-${atom.actionClass}-${atom.resource}`"
                                @change="
                                    toggleAtom(atom, ($event.target as HTMLInputElement).checked)
                                "
                            />
                            <span class="min-w-0 flex-1 truncate font-mono">
                                {{ actionLabel(atom.actionClass, widenTranslate(t)) }}
                            </span>
                            <span class="max-w-48 truncate text-muted-foreground">
                                {{ atom.resource }}
                            </span>
                        </li>
                    </ul>
                    <p class="text-muted-foreground">
                        {{ t("sessionSettings.memberPermissionRunSnapshot") }}
                    </p>
                </section>

                <p
                    v-if="error"
                    class="break-all text-destructive"
                    data-testid="session-member-detail-error"
                >
                    {{ error }}
                </p>
            </div>

            <SheetFooter class="border-t px-4 py-3">
                <Button variant="outline" :disabled="saving" @click="emit('update:open', false)">
                    {{ t("common.cancel") }}
                </Button>
                <Button
                    :disabled="
                        !participant ||
                        !canManage ||
                        saving ||
                        wakePolicyValidation.submitDisabled ||
                        respondPolicyValidation.submitDisabled
                    "
                    data-testid="session-member-detail-save"
                    @click="save"
                >
                    <LoaderCircle v-if="saving" class="size-3.5" aria-hidden="true" />
                    {{ t("common.save") }}
                </Button>
            </SheetFooter>
        </SheetContent>
    </Sheet>
</template>
