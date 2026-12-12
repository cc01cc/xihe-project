import { getCurrentScope, onScopeDispose, ref, watch, type Ref } from "vue";
import { logger } from "../lib/logger";
import {
    LAYOUT_BROADCAST_CHANNEL,
    LAYOUT_DEFAULT_REVISION,
    broadcastUserLayoutChange,
    getUserLayout,
    isLayoutRevisionConflict,
    patchUserLayout,
    userLayoutScopeKey,
    type UserLayoutChangedFields,
    type UserLayoutDurableField,
    type UserLayoutPatch,
    type UserLayoutPreferenceView,
    type UserLayoutScope,
} from "../services/userLayouts";

export type UserLayoutValues = Pick<
    UserLayoutPreferenceView,
    | "navWidth"
    | "treeWidth"
    | "dockWidth"
    | "orgTreeWidth"
    | "sessionOrder"
    | "pinnedPanelViews"
    | "mainFloorHintShown"
>;

const DURABLE_FIELDS: readonly UserLayoutDurableField[] = [
    "navWidth",
    "treeWidth",
    "dockWidth",
    "orgTreeWidth",
    "sessionOrder",
    "pinnedPanelViews",
    "mainFloorHintShown",
];

const WRITE_COALESCE_MS = 250;

function defaultValues(): UserLayoutValues {
    return {
        navWidth: null,
        treeWidth: null,
        dockWidth: null,
        orgTreeWidth: null,
        sessionOrder: [],
        pinnedPanelViews: [],
        mainFloorHintShown: false,
    };
}

function valuesFrom(view: UserLayoutPreferenceView): UserLayoutValues {
    return {
        navWidth: view.navWidth,
        treeWidth: view.treeWidth,
        dockWidth: view.dockWidth,
        orgTreeWidth: view.orgTreeWidth,
        sessionOrder: view.sessionOrder,
        pinnedPanelViews: view.pinnedPanelViews,
        mainFloorHintShown: view.mainFloorHintShown,
    };
}

function sanitizeStrings(value: readonly string[]): string[] {
    const seen = new Set<string>();
    const out: string[] = [];
    for (const item of value) {
        if (typeof item !== "string" || item.trim().length === 0 || seen.has(item)) continue;
        seen.add(item);
        out.push(item);
    }
    return out;
}

function changedFieldsOf(patch: UserLayoutPatch): UserLayoutChangedFields {
    return DURABLE_FIELDS.filter((field) => {
        if (patch[field] === undefined) return false;
        if (
            field === "navWidth" ||
            field === "treeWidth" ||
            field === "dockWidth" ||
            field === "orgTreeWidth"
        ) {
            return patch[field] !== null;
        }
        if (field === "sessionOrder" || field === "pinnedPanelViews") {
            return patch[field] !== null;
        }
        return true;
    });
}

function hasOnlyRevertingNulls(patch: UserLayoutPatch): boolean {
    return DURABLE_FIELDS.some((field) => patch[field] === null);
}

function sanitizePatch(patch: UserLayoutPatch): UserLayoutPatch {
    const next: UserLayoutPatch = { expectedRevision: patch.expectedRevision };
    if (patch.navWidth !== undefined) next.navWidth = patch.navWidth;
    if (patch.treeWidth !== undefined) next.treeWidth = patch.treeWidth;
    if (patch.dockWidth !== undefined) next.dockWidth = patch.dockWidth;
    if (patch.orgTreeWidth !== undefined) next.orgTreeWidth = patch.orgTreeWidth;
    if (patch.sessionOrder !== undefined && patch.sessionOrder !== null) {
        next.sessionOrder = sanitizeStrings(patch.sessionOrder);
    }
    if (patch.pinnedPanelViews !== undefined && patch.pinnedPanelViews !== null) {
        next.pinnedPanelViews = sanitizeStrings(patch.pinnedPanelViews);
    }
    if (patch.mainFloorHintShown !== undefined && patch.mainFloorHintShown !== null) {
        next.mainFloorHintShown = patch.mainFloorHintShown;
    }
    return next;
}

function mergePatch(left: UserLayoutPatch, right: UserLayoutPatch): UserLayoutPatch {
    const merged: Record<string, unknown> = { ...left, ...right };
    merged.expectedRevision = right.expectedRevision;
    return sanitizePatch(merged as UserLayoutPatch);
}

function applyPatch(values: UserLayoutValues, patch: UserLayoutPatch): UserLayoutValues {
    const next: UserLayoutValues = {
        ...values,
        sessionOrder: [...values.sessionOrder],
        pinnedPanelViews: [...values.pinnedPanelViews],
    };
    if (patch.navWidth !== undefined) next.navWidth = patch.navWidth;
    if (patch.treeWidth !== undefined) next.treeWidth = patch.treeWidth;
    if (patch.dockWidth !== undefined) next.dockWidth = patch.dockWidth;
    if (patch.orgTreeWidth !== undefined) next.orgTreeWidth = patch.orgTreeWidth;
    if (patch.sessionOrder !== undefined && patch.sessionOrder !== null) {
        next.sessionOrder = [...patch.sessionOrder];
    }
    if (patch.pinnedPanelViews !== undefined && patch.pinnedPanelViews !== null) {
        next.pinnedPanelViews = [...patch.pinnedPanelViews];
    }
    if (patch.mainFloorHintShown !== undefined && patch.mainFloorHintShown !== null) {
        next.mainFloorHintShown = patch.mainFloorHintShown;
    }
    return next;
}

export interface UserLayoutState {
    readonly values: Ref<UserLayoutValues | null>;
    readonly revision: Ref<number>;
    readonly loading: Ref<boolean>;
    readonly ready: Ref<boolean>;
    readonly scope: () => UserLayoutScope;
    reset(): void;
    reload(): Promise<void>;
    preview(patch: UserLayoutPatch): void;
    commit(patch: UserLayoutPatch): Promise<void>;
    /** Persist the pending batch now, skipping the 250ms coalescing window. */
    saveNow(): Promise<void>;
    flush(): Promise<void>;
    destroy(): void;
}

export interface UserLayoutOptions {
    readonly scope: () => UserLayoutScope;
    readonly autoLoad?: boolean;
}

/**
 * One CP-backed state per user scope.
 *
 * <p>The shell, settings and workbench all read the same widths. Separate instances
 * would each keep their own revision and each send a PATCH, so the first consumer
 * owns the instance and later ones share it.</p>
 */
const SHARED_STATES = new Map<string, UserLayoutState>();

function hasUsableScope(scope: UserLayoutScope): boolean {
    return scope.kind === "global" || scope.workspaceId.trim().length > 0;
}

function sameScopeKey(left: string, right: string): boolean {
    return left === right;
}

/**
 * CP-backed layout preference for one user scope.
 *
 * <p>The durable row owns only widths, session ordering, pinned panel views and the
 * one-time hint. Per-tab view state (open/active tabs, collapsed columns, focus,
 * current column) is browser-tab view state and is never sent here.</p>
 *
 * <p>Writes coalesce for 250ms into one partial PATCH carrying the revision of the
 * scope that created the batch. A 409 re-reads once and retries the same fields.
 * Broadcast revision gaps trigger a re-read; dirty fields are not overwritten.</p>
 */
export function useUserLayoutState(options: UserLayoutOptions): UserLayoutState {
    const scopeKey = userLayoutScopeKey(options.scope());
    const shared = SHARED_STATES.get(scopeKey);
    if (shared) return shared;

    const values = ref<UserLayoutValues | null>(null);
    const revision = ref(LAYOUT_DEFAULT_REVISION);
    const loading = ref(false);
    const ready = ref(false);
    const dirty = new Set<UserLayoutDurableField>();
    let pending: UserLayoutPatch | null = null;
    let pendingScope: UserLayoutScope | null = null;
    let pendingRevision = LAYOUT_DEFAULT_REVISION;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let writeChain: Promise<void> = Promise.resolve();
    let requestSequence = 0;
    let channel: BroadcastChannel | null = null;
    let activeScopeKey = scopeKey;
    let state: UserLayoutState | null = null;

    function destroy(): void {
        if (timer !== null) {
            clearTimeout(timer);
            timer = null;
        }
        channel?.close();
        channel = null;
    }

    function resetForSignedOut(): void {
        values.value = null;
        revision.value = LAYOUT_DEFAULT_REVISION;
        ready.value = true;
        loading.value = false;
        dirty.clear();
        pending = null;
        pendingScope = null;
        pendingRevision = LAYOUT_DEFAULT_REVISION;
        if (timer !== null) {
            clearTimeout(timer);
            timer = null;
        }
    }

    function applyView(view: UserLayoutPreferenceView): void {
        values.value = valuesFrom(view);
        revision.value = view.revision;
        ready.value = true;
    }

    function overlayDirty(base: UserLayoutValues): UserLayoutValues {
        if (!values.value) return base;
        const next = { ...base };
        if (dirty.has("navWidth")) next.navWidth = values.value.navWidth;
        if (dirty.has("treeWidth")) next.treeWidth = values.value.treeWidth;
        if (dirty.has("dockWidth")) next.dockWidth = values.value.dockWidth;
        if (dirty.has("orgTreeWidth")) next.orgTreeWidth = values.value.orgTreeWidth;
        if (dirty.has("sessionOrder")) next.sessionOrder = [...values.value.sessionOrder];
        if (dirty.has("pinnedPanelViews")) {
            next.pinnedPanelViews = [...values.value.pinnedPanelViews];
        }
        if (dirty.has("mainFloorHintShown")) {
            next.mainFloorHintShown = values.value.mainFloorHintShown;
        }
        return next;
    }

    async function reload(): Promise<void> {
        const currentScope = options.scope();
        const currentScopeKey = userLayoutScopeKey(currentScope);
        if (!sameScopeKey(currentScopeKey, activeScopeKey) && pending !== null) {
            await flush();
        }
        if (!sameScopeKey(currentScopeKey, activeScopeKey)) {
            dirty.clear();
        }
        activeScopeKey = currentScopeKey;
        if (!hasUsableScope(currentScope)) {
            requestSequence += 1;
            loading.value = false;
            applyView({
                scope: currentScope.kind,
                workspaceId: currentScope.kind === "workspace" ? currentScope.workspaceId : null,
                ...defaultValues(),
                schemaVersion: 1,
                revision: LAYOUT_DEFAULT_REVISION,
            });
            return;
        }
        const sequence = ++requestSequence;
        loading.value = true;
        try {
            const view = await getUserLayout(options.scope());
            if (
                sequence !== requestSequence ||
                userLayoutScopeKey(options.scope()) !== currentScopeKey
            ) {
                return;
            }
            applyView({ ...view, ...overlayDirty(valuesFrom(view)) });
        } catch (cause) {
            if (sequence !== requestSequence) return;
            logger.warn("Failed to load the user layout", cause);
            if (values.value === null) values.value = defaultValues();
            ready.value = true;
        } finally {
            if (sequence === requestSequence) loading.value = false;
        }
    }

    async function writePatch(
        patch: UserLayoutPatch,
        scope: UserLayoutScope,
    ): Promise<UserLayoutPreferenceView> {
        let sent = sanitizePatch(patch);
        try {
            return await patchUserLayout(scope, sent);
        } catch (cause) {
            if (!isLayoutRevisionConflict(cause)) throw cause;
            const current = await getUserLayout(scope);
            sent = sanitizePatch({
                ...sent,
                expectedRevision: current.revision,
            });
            return patchUserLayout(scope, sent);
        }
    }

    function flush(): Promise<void> {
        if (timer !== null) {
            clearTimeout(timer);
            timer = null;
        }
        const batch = pending;
        const batchScope = pendingScope ?? options.scope();
        const batchScopeKey = userLayoutScopeKey(batchScope);
        const batchRevision = pendingRevision;
        pending = null;
        pendingScope = null;
        pendingRevision = LAYOUT_DEFAULT_REVISION;
        if (!batch) return writeChain;
        activeScopeKey = batchScopeKey;
        const fields = changedFieldsOf(batch);
        if (fields.length === 0) return writeChain;
        const expectedRevision = batchRevision;
        writeChain = writeChain.then(async () => {
            try {
                const view = await writePatch({ ...batch, expectedRevision }, batchScope);
                const currentScopeKey = userLayoutScopeKey(options.scope());
                if (sameScopeKey(currentScopeKey, batchScopeKey)) {
                    const newerFields = pending ? changedFieldsOf(pending) : [];
                    for (const field of fields) {
                        if (!newerFields.includes(field)) dirty.delete(field);
                    }
                    applyView({ ...view, ...overlayDirty(valuesFrom(view)) });
                }
                broadcastUserLayoutChange({
                    scope: batchScopeKey,
                    revision: view.revision,
                    changedFields: fields,
                });
            } catch (cause) {
                logger.warn("Failed to persist the user layout", cause);
            }
        });
        return writeChain;
    }

    function preview(patch: UserLayoutPatch): void {
        const currentScope = options.scope();
        const currentScopeKey = userLayoutScopeKey(currentScope);
        if (pending !== null && pendingScope !== null) {
            const pendingKey = userLayoutScopeKey(pendingScope);
            if (!sameScopeKey(pendingKey, currentScopeKey)) {
                void flush();
                dirty.clear();
            }
        }
        if (hasOnlyRevertingNulls(patch)) {
            for (const field of DURABLE_FIELDS) {
                if (patch[field] === null) dirty.delete(field);
            }
        }
        const normalized = sanitizePatch({ ...patch, expectedRevision: revision.value });
        const base = pending ?? sanitizePatch({ expectedRevision: LAYOUT_DEFAULT_REVISION });
        if (!pending) {
            pendingScope = currentScope;
            pendingRevision = revision.value;
        }
        pending = mergePatch(base, normalized);
        for (const field of changedFieldsOf(normalized)) dirty.add(field);
        values.value = applyPatch(values.value ?? defaultValues(), normalized);
        if (timer !== null) return;
        timer = setTimeout(() => {
            timer = null;
            void flush();
        }, WRITE_COALESCE_MS);
    }

    function commit(patch: UserLayoutPatch): Promise<void> {
        preview(patch);
        return flush();
    }

    /** Persist before a navigation or unload without waiting for the debounce. */
    function saveNow(): Promise<void> {
        return flush();
    }

    function receive(message: {
        scope: string;
        revision: number;
        changedFields: UserLayoutChangedFields;
    }): void {
        if (message.scope !== userLayoutScopeKey(options.scope())) return;
        if (message.revision <= revision.value) return;
        void flush();
        void reload();
    }

    if (typeof BroadcastChannel !== "undefined") {
        try {
            channel = new BroadcastChannel(LAYOUT_BROADCAST_CHANNEL);
            channel.onmessage = (event: MessageEvent<unknown>) => {
                const message = event.data as {
                    scope?: unknown;
                    revision?: unknown;
                    changedFields?: unknown;
                } | null;
                if (
                    !message ||
                    typeof message.scope !== "string" ||
                    typeof message.revision !== "number" ||
                    !Array.isArray(message.changedFields)
                ) {
                    return;
                }
                const fields = message.changedFields.filter(
                    (field): field is UserLayoutDurableField =>
                        DURABLE_FIELDS.includes(field as UserLayoutDurableField),
                );
                receive({
                    scope: message.scope,
                    revision: message.revision,
                    changedFields: fields,
                });
            };
        } catch {
            channel = null;
        }
    }

    if (getCurrentScope()) {
        onScopeDispose(destroy);
    }

    if (options.autoLoad !== false) {
        watch(
            () => userLayoutScopeKey(options.scope()),
            () => void reload(),
            { immediate: true },
        );
    }

    state = {
        values,
        revision,
        loading,
        ready,
        scope: options.scope,
        reset: resetForSignedOut,
        reload,
        preview,
        commit,
        saveNow,
        flush,
        destroy,
    };
    const createdState = state;
    SHARED_STATES.set(scopeKey, createdState);
    if (getCurrentScope()) {
        onScopeDispose(() => {
            if (SHARED_STATES.get(scopeKey) === createdState) {
                SHARED_STATES.delete(scopeKey);
            }
        });
    }
    return createdState;
}
