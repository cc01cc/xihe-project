<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Search } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { Alert, AlertDescription, AlertTitle } from "../../../components/ui/alert";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import {
    api,
    ApiError,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
} from "../../../composables/api";
import { useAuthStore } from "../../../stores/auth";
import { useOrgUnitWrites } from "../composables/useOrgUnitWrites";

/**
 * task-1449：成员表里的「添加已有成员」内联行。
 *
 * <p>保留原「加成员」能力（按类型搜索候选、多选、逐个落位），但不占页顶工具栏。
 * 409 确认门仍由 `useOrgUnitWrites` 负责：先摊开服务端原文，用户确认后才带
 * `confirmAffected=true` 重发。</p>
 */
const props = defineProps<{ unit: ApiOrgUnitNode }>();
const emit = defineEmits<{ attached: []; close: []; cancel: [] }>();
const { t } = useI18n();
const auth = useAuthStore();

type MemberKind = ApiOrgUnitMember["memberKind"];

const kind = ref<MemberKind>("human");
const query = ref("");
const options = ref<Array<{ id: string; label: string }>>([]);
const labels = ref<Record<string, string>>({});
const selected = ref<string[]>([]);
const loading = ref(false);
const loadError = ref("");
const confirmPending = ref(false);
const rest = ref<string[]>([]);

const writes = useOrgUnitWrites({
    onWritten: () => {},
    callerId: () => auth.user?.id ?? null,
});

const selectedRows = computed(() =>
    selected.value.map((id) => ({ id, label: labels.value[id] ?? id })),
);

async function loadCandidates(): Promise<void> {
    loading.value = true;
    loadError.value = "";
    try {
        const rows = await api.listOrgUnitMemberCandidates(props.unit.id, {
            memberKind: kind.value,
            q: query.value,
        });
        options.value = rows.map((row) => ({ id: row.memberId, label: row.displayName }));
        for (const row of options.value) labels.value[row.id] = row.label;
    } catch (cause) {
        options.value = [];
        loadError.value =
            cause instanceof ApiError
                ? (cause.problem.detail ?? cause.problem.code)
                : String(cause);
    } finally {
        loading.value = false;
    }
}

let debounce: ReturnType<typeof setTimeout> | null = null;
watch(query, () => {
    if (debounce) clearTimeout(debounce);
    debounce = setTimeout(() => void loadCandidates(), 200);
});

watch(kind, () => {
    selected.value = [];
    labels.value = {};
    void loadCandidates();
});

onBeforeUnmount(() => {
    if (debounce) clearTimeout(debounce);
});

void loadCandidates();

function toggle(row: { id: string; label: string }, checked: boolean): void {
    labels.value[row.id] = row.label;
    selected.value = checked
        ? [...selected.value, row.id]
        : selected.value.filter((id) => id !== row.id);
}

function reset(): void {
    kind.value = "human";
    query.value = "";
    options.value = [];
    labels.value = {};
    selected.value = [];
    loading.value = false;
    loadError.value = "";
    confirmPending.value = false;
    rest.value = [];
    writes.clearProblem();
    writes.closeMemberMoveConfirmation();
}

function cancel(): void {
    reset();
    emit("cancel");
}

function finish(): void {
    reset();
    emit("attached");
    emit("close");
}

function submit(): void {
    if (selected.value.length === 0) return;
    confirmPending.value = true;
}

async function runQueue(ids: string[]): Promise<void> {
    const queue = [...ids];
    while (queue.length > 0) {
        const memberId = queue[0];
        const outcome = await writes.requestMemberMove({
            unitId: props.unit.id,
            memberId,
            memberKind: kind.value,
            memberName: labels.value[memberId] ?? memberId,
        });
        if (outcome === "done") {
            queue.shift();
            continue;
        }
        if (outcome === "needs-confirmation") {
            rest.value = queue.slice(1);
            return;
        }
        rest.value = [];
        return;
    }
    finish();
}

async function confirmAdd(): Promise<void> {
    confirmPending.value = false;
    await runQueue(selected.value);
}

async function confirmMove(): Promise<void> {
    if (!(await writes.confirmMemberMove())) return;
    if (rest.value.length > 0) {
        const pendingRest = rest.value;
        rest.value = [];
        await runQueue(pendingRest);
        return;
    }
    finish();
}
</script>

<template>
    <tr data-testid="org-member-attach-row">
        <td colspan="6" class="bg-muted/30 px-4 py-3">
            <div class="space-y-2">
                <div class="flex flex-wrap items-center gap-2">
                    <span class="text-sm font-medium">{{ t("orgMembers.attachTitle") }}</span>
                    <div
                        class="flex gap-1"
                        role="radiogroup"
                        :aria-label="t('orgMembers.writeMemberKindLabel')"
                    >
                        <Button
                            type="button"
                            role="radio"
                            :aria-checked="kind === 'human'"
                            :variant="kind === 'human' ? 'default' : 'outline'"
                            size="sm"
                            :disabled="confirmPending || !!writes.pendingMove.value"
                            data-testid="org-member-attach-kind-human"
                            @click="kind = 'human'"
                        >
                            {{ t("orgMembers.kindHuman") }}
                        </Button>
                        <Button
                            type="button"
                            role="radio"
                            :aria-checked="kind === 'agent_principal'"
                            :variant="kind === 'agent_principal' ? 'default' : 'outline'"
                            size="sm"
                            :disabled="confirmPending || !!writes.pendingMove.value"
                            data-testid="org-member-attach-kind-agent"
                            @click="kind = 'agent_principal'"
                        >
                            {{ t("orgMembers.kindAgent") }}
                        </Button>
                    </div>
                    <p class="text-xs text-muted-foreground">
                        {{ t("orgMembers.attachIntoUnit", { name: unit.name }) }}
                    </p>
                </div>

                <template v-if="!confirmPending && !writes.pendingMove.value">
                    <div class="relative max-w-md">
                        <Search class="absolute top-2 left-2 size-4 text-muted-foreground" />
                        <Input
                            v-model="query"
                            type="search"
                            class="pl-8"
                            :placeholder="t('orgMembers.writeSubjectSearch')"
                            :aria-label="t('orgMembers.writeSubjectSearch')"
                            data-testid="org-member-attach-search"
                        />
                    </div>
                    <p v-if="loading" class="text-xs text-muted-foreground">
                        {{ t("orgMembers.writeSubjectSearching") }}
                    </p>
                    <p v-else-if="loadError" class="text-xs break-words text-destructive">
                        {{ loadError }}
                    </p>
                    <ul v-else class="max-h-40 space-y-1 overflow-y-auto">
                        <li
                            v-for="row in options"
                            :key="row.id"
                            class="flex items-center gap-2 text-sm"
                            :title="row.id"
                        >
                            <input
                                type="checkbox"
                                :checked="selected.includes(row.id)"
                                :data-testid="`org-member-attach-pick-${row.id}`"
                                @change="toggle(row, ($event.target as HTMLInputElement).checked)"
                            />
                            <span class="min-w-0 truncate">{{ row.label }}</span>
                        </li>
                        <li
                            v-if="options.length === 0"
                            class="text-xs text-muted-foreground"
                            data-testid="org-member-attach-empty"
                        >
                            {{ t("orgMembers.writeSubjectEmpty") }}
                        </li>
                    </ul>
                </template>

                <div
                    v-else-if="confirmPending"
                    class="space-y-2"
                    data-testid="org-member-attach-confirm"
                >
                    <Alert>
                        <AlertTitle>{{ t("orgMembers.attachTitle") }}</AlertTitle>
                        <AlertDescription>{{
                            t("orgMembers.writeAddMemberDesc")
                        }}</AlertDescription>
                    </Alert>
                    <ul class="space-y-1 text-sm">
                        <li
                            v-for="row in selectedRows"
                            :key="row.id"
                            class="flex items-center gap-2 rounded bg-background px-2 py-1"
                        >
                            <span class="min-w-0 truncate">{{ row.label }}</span>
                        </li>
                    </ul>
                </div>

                <div v-if="writes.pendingMove.value" class="space-y-2">
                    <Alert variant="destructive">
                        <AlertTitle>{{ t("orgMembers.writeConfirmMoveTitle") }}</AlertTitle>
                        <AlertDescription>
                            <p
                                v-if="writes.pendingMove.value.serverCount !== null"
                                data-testid="org-member-attach-affected-count"
                            >
                                {{
                                    t("orgMembers.writeConfirmCount", {
                                        count: writes.pendingMove.value.serverCount,
                                    })
                                }}
                            </p>
                            <p v-else data-testid="org-member-attach-affected-count">
                                {{ t("orgMembers.writeConfirmCountUnknown") }}
                            </p>
                            <p
                                class="mt-1 font-mono text-xs break-words"
                                data-testid="org-member-attach-problem-detail"
                            >
                                {{ writes.pendingMove.value.detail }}
                            </p>
                        </AlertDescription>
                    </Alert>
                    <div class="text-xs text-muted-foreground">
                        <p class="font-medium text-foreground">
                            {{ t("orgMembers.writeConfirmDerivedTitle") }}
                        </p>
                        <p v-if="!writes.pendingMove.value.derivable">
                            {{ t("orgMembers.writeConfirmDerivedNone") }}
                        </p>
                        <p v-else-if="writes.pendingMove.value.derived.length === 0">
                            {{ t("orgMembers.writeConfirmDerivedEmpty") }}
                        </p>
                        <ul
                            v-else
                            class="list-disc pl-4"
                            data-testid="org-member-attach-affected-list"
                        >
                            <li v-for="row in writes.pendingMove.value.derived" :key="row.id">
                                {{ row.name }}
                            </li>
                        </ul>
                        <p class="mt-1" data-testid="org-member-attach-affected-partial">
                            {{ t("orgMembers.writeConfirmDerivedPartial") }}
                        </p>
                    </div>
                    <p v-if="writes.pendingMove.value.isSelf" class="text-xs text-destructive">
                        {{ t("orgMembers.writeConfirmSelf") }}
                    </p>
                </div>

                <Alert
                    v-if="writes.problem.value"
                    variant="destructive"
                    data-testid="org-member-attach-problem"
                >
                    <AlertTitle>{{ t("orgMembers.writeProblemTitle") }}</AlertTitle>
                    <AlertDescription>
                        <p class="font-mono text-xs break-words">
                            {{ writes.problem.value.code || "—" }} ·
                            {{ writes.problem.value.detail || "—" }}
                        </p>
                    </AlertDescription>
                </Alert>

                <div class="flex flex-wrap justify-end gap-2">
                    <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        :disabled="writes.busy.value"
                        @click="cancel"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        v-if="writes.pendingMove.value"
                        type="button"
                        size="sm"
                        data-testid="org-member-attach-confirm-move"
                        :disabled="writes.busy.value"
                        @click="void confirmMove()"
                    >
                        {{
                            writes.busy.value
                                ? t("orgMembers.writeBusy")
                                : t("orgMembers.writeConfirmMove")
                        }}
                    </Button>
                    <Button
                        v-else-if="confirmPending"
                        type="button"
                        size="sm"
                        data-testid="org-member-attach-confirm-add"
                        :disabled="writes.busy.value"
                        @click="void confirmAdd()"
                    >
                        {{
                            writes.busy.value
                                ? t("orgMembers.writeBusy")
                                : t("orgMembers.writeSubmit")
                        }}
                    </Button>
                    <Button
                        v-else
                        type="button"
                        size="sm"
                        data-testid="org-member-attach-submit"
                        :disabled="selected.length === 0 || writes.busy.value"
                        @click="submit"
                    >
                        <LoaderCircle v-if="writes.busy.value" class="mr-1 size-3" />
                        {{
                            writes.busy.value
                                ? t("orgMembers.writeBusy")
                                : t("orgMembers.writeSubmit")
                        }}
                    </Button>
                </div>
            </div>
        </td>
    </tr>
</template>
