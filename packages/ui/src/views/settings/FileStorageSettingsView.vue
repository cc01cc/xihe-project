<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { RefreshCw, Save } from "@lucide/vue";
import MotionStateIcon from "../../components/MotionStateIcon.vue";
import FileStorageRootsPanel from "../../components/settings/FileStorageRootsPanel.vue";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import { Button } from "../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../components/ui/empty";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import {
    getInstanceManifest,
    normalizeManifestPath,
    patchInstanceManifest,
    validateStorageRoots,
    type InstanceManifestPatch,
    type ManifestStorageRoot,
    type ManifestValidationIssue,
} from "../../services/instanceManifest";
import { useAuthStore } from "../../stores/auth";
import InstanceReadonlyNotice from "./InstanceReadonlyNotice.vue";
import SettingsForbiddenView from "./SettingsForbiddenView.vue";

const WRITE_ATOM = "WRITE_INSTANCE_CONTENT";
const READ_ATOM = "READ_INSTANCE_CONTENT";

const t = useT();
const auth = useAuthStore();

const loading = ref(false);
const saving = ref(false);
const error = ref<ErrorPresentation | null>(null);
const result = ref<string | null>(null);
const revision = ref<number | null>(null);
const etag = ref("");
const sha256 = ref("");
const roots = ref<ManifestStorageRoot[]>([]);
const initial = ref<ManifestStorageRoot[]>([]);
const permissionsChecked = ref(false);
const conflict = ref(false);
const loadFailed = ref(false);

const canWrite = computed(() => auth.hasInstanceAtom(WRITE_ATOM));
const canRead = computed(() => auth.canReadInstanceContent);
const readDenied = computed(
    () => permissionsChecked.value && !canRead.value && auth.selfPermissionsStatus !== "error",
);

const dirty = computed(() => JSON.stringify(roots.value) !== JSON.stringify(initial.value));
const canSave = computed(() => canWrite.value && dirty.value && !saving.value && !loading.value);

function storageRootIssueCopy(issue: ManifestValidationIssue): string {
    switch (issue.code) {
        case "default-missing":
            return t("files.storage.issueDefaultMissing");
        case "default-disabled":
            return t("files.storage.issueDefaultDisabled");
        case "quota-not-positive":
            return t("files.storage.issueQuota", { index: issue.index + 1 });
        case "root-id-format":
            return t("files.storage.issueRootIdFormat", { index: issue.index + 1 });
        case "root-id-duplicate":
            return t("files.storage.issueRootIdDuplicate", { index: issue.index + 1 });
        default:
            return t("files.storage.issuePath", { index: issue.index + 1 });
    }
}

function errorPresentation(cause: unknown, fallback: string): ErrorPresentation {
    const code =
        typeof cause === "object" &&
        cause !== null &&
        "problem" in cause &&
        typeof (cause as { problem?: { code?: unknown } }).problem?.code === "string"
            ? (cause as { problem: { code: string } }).problem.code
            : "";
    if (code === "INSTANCE_MANIFEST_UNAVAILABLE") {
        return {
            copy: t("settings.ia.fileStorageUnavailable"),
            code,
            technicalDetail:
                typeof cause === "object" && cause !== null && "problem" in cause
                    ? ((cause as { problem?: { detail?: string } }).problem?.detail ?? null)
                    : null,
        };
    }
    if (
        typeof cause === "object" &&
        cause !== null &&
        "problem" in cause &&
        (cause as { problem?: { code?: unknown } }).problem?.code === "INSTANCE_MANIFEST_CONFLICT"
    ) {
        conflict.value = true;
        return {
            copy: t("files.storage.conflict"),
            code: "INSTANCE_MANIFEST_CONFLICT",
            technicalDetail:
                typeof cause === "object" && cause !== null && "problem" in cause
                    ? ((cause as { problem?: { detail?: string } }).problem?.detail ?? null)
                    : null,
        };
    }
    return presentCauseError(widenTranslate(t), cause, fallback);
}

function adopt(view: Awaited<ReturnType<typeof getInstanceManifest>>) {
    revision.value = view.view.revision;
    sha256.value = view.view.sha256;
    etag.value = view.etag;
    roots.value = view.view.storageRoots.map((root) => ({ ...root }));
    initial.value = view.view.storageRoots.map((root) => ({ ...root }));
}

async function load(options: { preserveError?: boolean } = {}) {
    if (!canRead.value) return;
    loading.value = true;
    loadFailed.value = false;
    if (!options.preserveError) error.value = null;
    result.value = null;
    conflict.value = false;
    try {
        adopt(await getInstanceManifest());
    } catch (cause) {
        loadFailed.value = true;
        if (!options.preserveError) {
            error.value = errorPresentation(cause, t("files.storage.loadFailed"));
        }
    } finally {
        loading.value = false;
    }
}

async function save() {
    if (!canSave.value) return;
    error.value = null;
    result.value = null;
    conflict.value = false;
    const issue = validateStorageRoots(roots.value)[0];
    if (issue) {
        error.value = presentCauseError(widenTranslate(t), null, storageRootIssueCopy(issue));
        return;
    }
    saving.value = true;
    try {
        const initialById = new Map(initial.value.map((root) => [root.rootId, root]));
        const currentIds = new Set(roots.value.map((root) => root.rootId));
        const addedRoots = roots.value.filter((root) => !initialById.has(root.rootId));
        const removedRootIds = initial.value
            .filter((root) => root.rootId !== "default" && !currentIds.has(root.rootId))
            .map((root) => root.rootId);
        const editedRoot = roots.value.find((root) => {
            const before = initialById.get(root.rootId);
            return before !== undefined && JSON.stringify(before) !== JSON.stringify(root);
        });
        // The launcher's `instance edit --storage-root` replaces the whole row by rootId and
        // normalizes unchecked fields (kind/quota/priority/enabled) to its defaults. Re-sending
        // observed rows would therefore overwrite them; edits stay blocked until a field-level
        // launcher command exists.
        if (editedRoot) {
            error.value = presentCauseError(widenTranslate(t), null, t("files.storage.editGap"));
            return;
        }
        if (addedRoots.length === 0 && removedRootIds.length === 0) {
            error.value = presentCauseError(widenTranslate(t), null, t("files.storage.saveFailed"));
            return;
        }
        const patch: InstanceManifestPatch = {
            expectedRevision: revision.value ?? 0,
            expectedSha256: sha256.value,
            ...(addedRoots.length > 0
                ? {
                      storageRoots: addedRoots.map((root) => ({
                          rootId: root.rootId.trim(),
                          path: normalizeManifestPath(root.path),
                      })),
                  }
                : {}),
            ...(removedRootIds.length > 0 ? { removeStorageRootIds: removedRootIds } : {}),
        };
        adopt(await patchInstanceManifest(patch, etag.value));
        result.value = t("files.storage.saved");
    } catch (cause) {
        error.value = errorPresentation(cause, t("files.storage.saveFailed"));
        if (conflict.value) await load({ preserveError: true });
    } finally {
        saving.value = false;
    }
}

function discard() {
    roots.value = initial.value.slice();
    error.value = null;
    result.value = null;
    conflict.value = false;
}

function addRoot(root: ManifestStorageRoot) {
    roots.value = [...roots.value, root];
    error.value = null;
    result.value = null;
}

function removeRoot(rootId: string) {
    if (rootId === "default") return;
    roots.value = roots.value.filter((root) => root.rootId !== rootId);
    error.value = null;
    result.value = null;
}

onMounted(async () => {
    await auth.ensureSelfPermissions();
    permissionsChecked.value = true;
    await load();
});
</script>

<template>
    <div data-testid="settings-file-storage" class="space-y-4">
        <SettingsForbiddenView v-if="readDenied" :atom="READ_ATOM" />
        <SettingsSectionCard
            v-else
            :title="t('files.storage.title')"
            :description="t('files.storage.description')"
        >
            <template #actions>
                <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    :disabled="loading || saving || !canRead"
                    :aria-label="t('files.storage.refresh')"
                    data-testid="file-storage-refresh"
                    @click="load"
                >
                    <MotionStateIcon v-if="loading" :icon="RefreshCw" size="size-4" />
                    <RefreshCw v-else class="size-4" />
                    {{ t("files.storage.refresh") }}
                </Button>
            </template>

            <div
                class="mb-3 flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-muted-foreground"
            >
                <span v-if="revision !== null" data-testid="file-storage-revision">
                    {{ t("files.storage.revision", { revision }) }}
                </span>
                <span v-if="sha256" data-testid="file-storage-sha">
                    {{ t("files.storage.sha", { sha: sha256.slice(0, 8) }) }}
                </span>
            </div>

            <p
                v-if="error"
                data-testid="file-storage-error"
                class="mb-3 rounded-md border border-destructive/30 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                role="alert"
            >
                {{ error.copy }}
            </p>
            <details
                v-if="error && (error.code || error.technicalDetail)"
                class="mb-3 text-xs text-muted-foreground"
            >
                <summary class="cursor-pointer">{{ t("errors.technicalDetail") }}</summary>
                <code v-if="error.code" class="mt-1 block">{{ error.code }}</code>
                <pre
                    v-if="error.technicalDetail"
                    class="mt-1 whitespace-pre-wrap break-words rounded bg-muted/40 p-2"
                    >{{ error.technicalDetail }}</pre>
            </details>
            <p
                v-else-if="result"
                data-testid="file-storage-result"
                class="mb-3 text-xs text-muted-foreground"
            >
                {{ result }}
            </p>

            <p
                v-if="loading"
                class="text-sm text-muted-foreground"
                data-testid="file-storage-loading"
            >
                {{ t("files.storage.loading") }}
            </p>
            <div v-else-if="!loadFailed" class="space-y-3">
                <Empty
                    v-if="roots.length === 0"
                    data-testid="file-storage-empty"
                    class="border-border"
                >
                    <EmptyHeader>
                        <EmptyTitle>{{ t("files.storage.emptyTitle") }}</EmptyTitle>
                        <EmptyDescription>{{ t("files.storage.emptyBody") }}</EmptyDescription>
                    </EmptyHeader>
                </Empty>
                <FileStorageRootsPanel
                    :roots="roots"
                    :readonly="!canWrite"
                    @add="addRoot"
                    @remove="removeRoot"
                />
                <div class="flex flex-wrap items-center gap-2 border-t pt-3">
                    <Button
                        v-if="canWrite"
                        type="button"
                        :disabled="!canSave"
                        data-testid="file-storage-save"
                        @click="save"
                    >
                        <Save class="size-4" aria-hidden="true" />
                        {{ t("files.storage.save") }}
                    </Button>
                    <Button
                        v-if="canWrite"
                        type="button"
                        variant="outline"
                        :disabled="!dirty"
                        data-testid="file-storage-discard"
                        @click="discard"
                    >
                        {{ t("files.storage.discard") }}
                    </Button>
                </div>
            </div>
            <InstanceReadonlyNotice
                v-if="permissionsChecked && !canWrite"
                :atom="WRITE_ATOM"
                :label="t('settings.permissionAtom.writeInstanceContent')"
            />
        </SettingsSectionCard>
    </div>
</template>
