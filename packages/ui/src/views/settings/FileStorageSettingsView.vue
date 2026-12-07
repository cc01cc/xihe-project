<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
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
    type ManifestStorageRoot,
} from "../../services/instanceManifest";
import { useAuthStore } from "../../stores/auth";
import InstanceReadonlyNotice from "./InstanceReadonlyNotice.vue";
import SettingsForbiddenView from "./SettingsForbiddenView.vue";

const WRITE_ATOM = "WRITE_INSTANCE_CONTENT";
const READ_ATOM = "READ_INSTANCE_CONTENT";

const { t } = useI18n();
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

const canWrite = computed(() => auth.hasInstanceAtom(WRITE_ATOM));
const canRead = computed(() => auth.canReadInstanceContent);
const readDenied = computed(
    () => permissionsChecked.value && !canRead.value && auth.selfPermissionsStatus !== "error",
);

const dirty = computed(() => JSON.stringify(roots.value) !== JSON.stringify(initial.value));
const canSave = computed(() => canWrite.value && dirty.value && !saving.value && !loading.value);

function errorPresentation(cause: unknown, fallback: string): ErrorPresentation {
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
    return presentCauseError(t, cause, fallback);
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
    if (!options.preserveError) error.value = null;
    result.value = null;
    conflict.value = false;
    try {
        adopt(await getInstanceManifest());
    } catch (cause) {
        if (!options.preserveError) {
            error.value = errorPresentation(cause, t("files.storage.loadFailed"));
        }
    } finally {
        loading.value = false;
    }
}

async function save() {
    if (!canSave.value) return;
    saving.value = true;
    error.value = null;
    result.value = null;
    conflict.value = false;
    try {
        // The launcher's `instance edit --storage-root` replaces the whole row by rootId and
        // normalizes unchecked fields (kind/quota/priority/enabled) to its defaults. Re-sending
        // observed rows would therefore overwrite them. Only send roots that were added here.
        const seen = new Set(initial.value.map((root) => root.rootId));
        const addedRoots = roots.value.filter((root) => !seen.has(root.rootId));
        if (addedRoots.length === 0) {
            // `dirty` can only change through the add action today; guard anyway so a future
            // edit surface cannot send a body with `storageRoots: []` and get a 400.
            error.value = presentCauseError(t, null, t("files.storage.saveFailed"));
            return;
        }
        adopt(
            await patchInstanceManifest(
                {
                    expectedRevision: revision.value ?? 0,
                    expectedSha256: sha256.value,
                    storageRoots: addedRoots.map((root) => ({
                        rootId: root.rootId.trim(),
                        kind: "local",
                        path: normalizeManifestPath(root.path),
                        // Display-only until the launcher has a full-row edit command.
                        quotaBytes: root.quotaBytes,
                        priority: root.priority,
                        enabled: root.enabled,
                    })),
                },
                etag.value,
            ),
        );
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
            <Empty
                v-else-if="roots.length === 0"
                data-testid="file-storage-empty"
                class="border-border"
            >
                <EmptyHeader>
                    <EmptyTitle>{{ t("files.storage.emptyTitle") }}</EmptyTitle>
                    <EmptyDescription>{{ t("files.storage.emptyBody") }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
            <div v-else class="space-y-3">
                <FileStorageRootsPanel :roots="roots" :readonly="!canWrite" @add="addRoot" />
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
