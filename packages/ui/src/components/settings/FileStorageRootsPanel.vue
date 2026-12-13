<script setup lang="ts">
import { computed, ref } from "vue";
import { useT } from "@/i18n/useT";
import { Plus, Trash2 } from "@lucide/vue";
import { Button } from "../ui/button";
import { Input } from "../ui/input";
import { validateField } from "../../lib/formValidation";
import { formatFileSize } from "../../lib/fileSize";
import {
    manifestPathKey,
    normalizeManifestPath,
    type ManifestStorageRoot,
} from "../../services/instanceManifest";

const t = useT();

const props = defineProps<{
    roots: ManifestStorageRoot[];
    readonly: boolean;
}>();
const emit = defineEmits<{
    add: [root: ManifestStorageRoot];
    remove: [rootId: string];
}>();

const newRootId = ref(props.roots.length === 0 ? "default" : "extra");
const newPath = ref("");

/** The launcher's `parseStorageRoot` always writes these, so the form must not imply otherwise. */
const LAUNCHER_QUOTA_BYTES = 50 * 1024 * 1024 * 1024;
const LAUNCHER_PRIORITY = 0;

const ROOT_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
const localError = ref<string | null>(null);

const newRootAvailable = computed(() =>
    props.roots.every((root) => root.rootId.trim() !== newRootId.value.trim()),
);
/**
 * 两个新增字段接入共享校验器：rootId 必填 + ≤64（字符集/首字符仍由本文件既有的 ROOT_ID 正则预检）；
 * path 只判「必填 + 长度档 + 控制字符」——根路径形态（盘符 / 绝对路径 / 不得含 ..）是产品判据，
 * 仍走既有 overlapsExistingRoot 与路径正则。
 */
const tried = ref(false);
const rootIdValidation = computed(() =>
    validateField("text.required.short", newRootId.value, { touched: tried.value }),
);
const pathValidation = computed(() =>
    validateField("text.required.long", newPath.value, { touched: tried.value }),
);
const formDisabled = computed(() => !rootIdValidation.value.valid || !pathValidation.value.valid);

function overlapsExistingRoot(path: string): boolean {
    const candidate = manifestPathKey(path);
    return props.roots.some((root) => {
        const existing = manifestPathKey(root.path);
        return (
            existing.length > 0 &&
            (candidate === existing ||
                candidate.startsWith(`${existing}/`) ||
                existing.startsWith(`${candidate}/`))
        );
    });
}

function addRoot() {
    tried.value = true;
    if (props.readonly) return;
    const rootId = newRootId.value.trim();
    const path = normalizeManifestPath(newPath.value);
    if (!ROOT_ID.test(rootId)) {
        localError.value = t("files.storage.issueRootIdFormat", { index: props.roots.length + 1 });
        return;
    }
    if (!newRootAvailable.value) {
        localError.value = t("files.storage.issueRootIdDuplicate", {
            index: props.roots.length + 1,
        });
        return;
    }
    if (
        !path ||
        !(/^[A-Za-z]:\//.test(path) || path.startsWith("/")) ||
        path.split("/").includes("..")
    ) {
        localError.value = t("files.storage.issuePath", { index: props.roots.length + 1 });
        return;
    }
    if (overlapsExistingRoot(path)) {
        localError.value = t("files.storage.issuePath", { index: props.roots.length + 1 });
        return;
    }
    if (formDisabled.value) return;
    localError.value = null;
    emit("add", {
        rootId,
        kind: "local",
        path,
        quotaBytes: LAUNCHER_QUOTA_BYTES,
        priority: LAUNCHER_PRIORITY,
        enabled: true,
    });
    newRootId.value = "extra";
    newPath.value = "";
}

function removeRoot(root: ManifestStorageRoot) {
    if (props.readonly || root.rootId === "default") return;
    localError.value = null;
    emit("remove", root.rootId);
}
</script>

<template>
    <div data-testid="file-storage-roots" class="space-y-3">
        <p class="text-xs text-muted-foreground">
            {{ t("files.storage.rootsHint") }}
        </p>
        <ul
            v-if="roots.length > 0"
            data-testid="file-storage-roots-list"
            class="divide-y divide-border rounded-md border"
        >
            <li
                v-for="(root, index) in roots"
                :key="root.rootId"
                :data-testid="`file-storage-root-${index}`"
                class="flex flex-wrap items-center gap-x-4 gap-y-1 px-3 py-2 text-xs"
            >
                <code class="font-semibold">{{ root.rootId }}</code>
                <code class="min-w-0 flex-1 truncate font-mono text-muted-foreground">
                    {{ root.path }}
                </code>
                <span>{{ root.kind }}</span>
                <span>{{ formatFileSize(root.quotaBytes) }}</span>
                <span>{{ t("files.storage.priorityShort", { priority: root.priority }) }}</span>
                <span :class="root.enabled ? '' : 'text-muted-foreground'">
                    {{ root.enabled ? t("files.storage.on") : t("files.storage.off") }}
                </span>
                <Button
                    v-if="!readonly && root.rootId !== 'default'"
                    type="button"
                    variant="ghost"
                    size="sm"
                    :aria-label="`${t('files.storage.remove')} ${root.rootId}`"
                    :data-testid="`file-storage-remove-${index}`"
                    @click="removeRoot(root)"
                >
                    <Trash2 class="size-3.5" aria-hidden="true" />
                    {{ t("files.storage.remove") }}
                </Button>
            </li>
        </ul>

        <p
            v-if="localError"
            data-testid="file-storage-add-error"
            class="rounded-md border border-destructive/30 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            role="alert"
        >
            {{ localError }}
        </p>

        <form
            v-if="!readonly"
            class="grid gap-2 border-t pt-3 md:grid-cols-[9rem_minmax(0,1fr)_auto]"
            data-testid="file-storage-add"
            @submit.prevent="addRoot"
        >
            <label class="text-xs">
                <span class="mb-1 block text-muted-foreground">
                    {{ t("files.storage.newRootId") }}
                </span>
                <Input
                    v-model="newRootId"
                    data-form-field="text.required.short"
                    data-testid="file-storage-new-root-id"
                />
                <p v-if="rootIdValidation.showError" class="text-xs text-destructive">
                    {{ t(rootIdValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="min-w-0 text-xs">
                <span class="mb-1 block text-muted-foreground">
                    {{ t("files.storage.newPath") }}
                </span>
                <Input
                    v-model="newPath"
                    data-form-field="text.required.long"
                    class="font-mono"
                    :placeholder="t('files.storage.pathPlaceholder')"
                    data-testid="file-storage-new-path"
                />
                <p v-if="pathValidation.showError" class="text-xs text-destructive">
                    {{ t(pathValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <div class="flex items-end">
                <Button
                    type="submit"
                    variant="outline"
                    :disabled="
                        readonly || !newRootId.trim() || !newPath.trim() || (tried && formDisabled)
                    "
                    data-testid="file-storage-add-root"
                >
                    <Plus class="size-4" aria-hidden="true" />
                    {{ t("files.storage.add") }}
                </Button>
            </div>
        </form>
        <p v-if="!readonly" class="text-xs text-muted-foreground">
            {{ t("files.storage.editGap") }}
        </p>
    </div>
</template>
