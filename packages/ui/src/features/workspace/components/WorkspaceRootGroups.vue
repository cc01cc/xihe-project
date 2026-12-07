<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { ChevronRight, Folder, FolderOpen } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import type { ApiNestedRepoItem, ApiWorkspaceRoot } from "../../../composables/api";
import type { RootTreeState } from "../stores/workspaceTreeModel";
import { useWorkspaceStore } from "../stores/workspace";
import FileTree from "./FileTree.vue";

interface WorkspaceRootGroup {
    root: ApiWorkspaceRoot;
    isDefault: boolean;
    label: string;
    expanded: boolean;
    state: RootTreeState;
}

defineProps<{
    groups: WorkspaceRootGroup[];
    filteredTree: { query: string } | null;
    undeclaredNestedRepos: ApiNestedRepoItem[];
    canDeclareNestedRepo: boolean;
    declaringNestedRepo: boolean;
}>();

defineEmits<{
    "declare-nested-repo": [path: string];
}>();

const { t } = useI18n();
const ws = useWorkspaceStore();
</script>

<template>
    <div data-testid="workspace-tree-grouped" class="flex-1 overflow-y-auto py-1 px-1">
        <section
            v-for="group in groups"
            :key="group.root.id"
            data-testid="workspace-tree-root-group"
        >
            <button
                type="button"
                data-testid="workspace-tree-root-header"
                :aria-expanded="group.expanded"
                :data-default="group.isDefault ? 'true' : undefined"
                :data-access="group.root.access"
                class="flex w-full items-center gap-1 rounded px-1 py-1 text-left text-xs font-medium text-muted-foreground transition-colors hover:bg-accent/50 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :class="group.expanded ? 'bg-accent/40 text-foreground' : ''"
                @click="ws.toggleRoot(group.root.id)"
            >
                <ChevronRight
                    class="size-3.5 shrink-0 transition-transform"
                    :class="group.expanded ? 'rotate-90' : ''"
                    aria-hidden="true"
                />
                <component
                    :is="group.expanded ? FolderOpen : Folder"
                    class="size-3.5 shrink-0"
                    aria-hidden="true"
                />
                <span
                    data-testid="workspace-tree-root-label"
                    class="min-w-0 flex-1 truncate"
                    :title="group.label"
                    >{{ group.label }}</span
                >
                <span
                    v-if="group.isDefault"
                    data-testid="workspace-tree-root-default"
                    class="shrink-0 rounded border border-primary/40 bg-primary/10 px-1 text-[10px] text-primary"
                >
                    {{ t("sessionSettings.workingRootDefaultBadge") }}
                </span>
                <span
                    data-testid="workspace-tree-root-access"
                    class="shrink-0 rounded border border-border px-1 text-[10px]"
                >
                    {{
                        group.root.access === "read"
                            ? t("sessionSettings.workingRootAccessRead")
                            : t("sessionSettings.workingRootAccessWrite")
                    }}
                </span>
            </button>
            <div v-if="group.expanded" class="pb-1">
                <div
                    v-if="!group.isDefault && group.state.loading"
                    data-testid="workspace-tree-root-loading"
                    class="flex items-center justify-center py-2"
                >
                    <LoaderCircle class="size-4 text-muted-foreground" aria-hidden="true" />
                </div>
                <div
                    v-else-if="!group.isDefault && group.state.error"
                    data-testid="workspace-tree-root-error"
                    role="alert"
                    class="mx-1 mt-1 flex items-start gap-2 rounded-md border border-destructive/40 bg-background px-2 py-1.5 text-xs text-destructive"
                >
                    <p class="min-w-0 flex-1 line-clamp-2">{{ group.state.error }}</p>
                    <button
                        type="button"
                        data-testid="workspace-tree-root-retry"
                        class="shrink-0 rounded border px-1.5 py-0.5 font-medium text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        @click="ws.loadRootTree(group.root.id)"
                    >
                        {{ t("workspace.retry") }}
                    </button>
                </div>
                <p
                    v-else-if="
                        !group.isDefault && group.state.loaded && group.state.nodes.length === 0
                    "
                    data-testid="workspace-tree-root-empty"
                    class="px-2 py-1.5 text-xs text-muted-foreground"
                >
                    {{ t("workspace.rootEmpty") }}
                </p>
                <FileTree
                    v-else-if="group.isDefault"
                    :search-query="filteredTree?.query ?? ''"
                    :root-id="group.root.id"
                    :nested-repos="undeclaredNestedRepos"
                    :nested-repo-can-declare="canDeclareNestedRepo"
                    :nested-repo-declaring="declaringNestedRepo"
                    @declare-nested-repo="$emit('declare-nested-repo', $event)"
                />
                <FileTree
                    v-else
                    :nodes="group.state.nodes"
                    :root-id="group.root.id"
                    :search-query="filteredTree?.query ?? ''"
                    :nested-repos="undeclaredNestedRepos"
                    :nested-repo-can-declare="canDeclareNestedRepo"
                    :nested-repo-declaring="declaringNestedRepo"
                    @declare-nested-repo="$emit('declare-nested-repo', $event)"
                />
            </div>
        </section>
    </div>
</template>
