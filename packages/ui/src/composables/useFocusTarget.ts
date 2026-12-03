import { nextTick, onScopeDispose, ref, watch, type Ref } from "vue";
import { parseFocusTarget, type EntityKind, type FocusTarget } from "../lib/entityRoutes";
import { focusQueryState } from "../lib/entityPeek";

export interface UseFocusTargetOptions {
    /**
     * Entity kind this page owns. The query parser is shared; a page that receives
     * a target for another kind does nothing instead of stealing the focus.
     */
    kind: EntityKind;
    /** Reactive query source (`route.query`). */
    query: Ref<Record<string, unknown>> | (() => Record<string, unknown>);
    /** Whether page data has finished loading. A target is applied only when ready. */
    ready: Ref<boolean> | (() => boolean);
    /** Selector for the target element. Return null when the row is not rendered. */
    selector: (id: string) => string | null;
    /** Called once when the complete target has been applied. */
    onApply?: (id: string) => void;
    /** Optional hook invoked after the row is found so pages can focus/select it. */
    onTargetReady?: (id: string, element: HTMLElement) => void;
}

export interface UseFocusTargetResult {
    /** Nullable id for the current route and this page kind. */
    focusedId: Ref<string | null>;
    /** Briefly true while the target row is highlighted. */
    highlightedId: Ref<string | null>;
    /** Applies a focus target once; returns true when an element was found. */
    apply: () => Promise<boolean>;
    /** Resets tracked state when a new target should be re-applied. */
    reset: () => void;
}

export const FOCUS_HIGHLIGHT_MS = 3200;

function readQuery(source: UseFocusTargetOptions["query"]): Record<string, unknown> {
    return typeof source === "function" ? source() : source.value;
}

function readReady(source: UseFocusTargetOptions["ready"]): boolean {
    return typeof source === "function" ? source() : source.value;
}

function parseCurrent(query: Record<string, unknown>): FocusTarget | null {
    return parseFocusTarget(query);
}

export function useFocusTarget(options: UseFocusTargetOptions): UseFocusTargetResult {
    const focusedId = ref<string | null>(null);
    const highlightedId = ref<string | null>(null);
    const appliedKeys = new Set<string>();
    let lastReady = readReady(options.ready);
    let halted = false;
    let timer: ReturnType<typeof setTimeout> | null = null;

    function clearHighlight(): void {
        if (timer) {
            clearTimeout(timer);
            timer = null;
        }
        highlightedId.value = null;
    }

    function markHighlighted(id: string): void {
        highlightedId.value = id;
        if (timer) clearTimeout(timer);
        timer = setTimeout(() => {
            highlightedId.value = null;
            timer = null;
        }, FOCUS_HIGHLIGHT_MS);
    }

    function reset(): void {
        focusedId.value = null;
        clearHighlight();
        appliedKeys.clear();
        halted = true;
    }

    async function apply(): Promise<boolean> {
        halted = false;
        const target = focusQueryState(parseCurrent(readQuery(options.query)), options.kind);
        focusedId.value = target?.id ?? null;
        if (!target || !readReady(options.ready)) {
            clearHighlight();
            return false;
        }
        if (appliedKeys.has(target.key)) {
            const existing = options.selector(target.id);
            const mounted =
                existing === null ? null : (document.querySelector(existing) as HTMLElement | null);
            if (mounted) markHighlighted(target.id);
            return false;
        }
        // Highlight is declarative: the target is selected as soon as data is ready.
        // Scroll/focus below are imperative and may wait for an asynchronously mounted row.
        markHighlighted(target.id);
        options.onApply?.(target.id);

        const selector = options.selector(target.id);
        const element = await findElement(selector);
        if (!element || halted) return false;

        appliedKeys.add(target.key);
        options.onTargetReady?.(target.id, element);
        element.scrollIntoView?.({ block: "center" });
        element.focus?.({ preventScroll: true });
        return true;
    }

    async function findElement(selector: string | null): Promise<HTMLElement | null> {
        if (selector === null) return null;
        // Reka tabs switch panels asynchronously. Poll the mounted DOM briefly
        // instead of baking a page-specific tick count into every caller.
        const deadline = Date.now() + 250;
        while (Date.now() <= deadline) {
            await nextTick();
            const element = document.querySelector(selector) as HTMLElement | null;
            if (element) return element;
            await new Promise<void>((resolve) => setTimeout(resolve, 16));
        }
        return document.querySelector(selector) as HTMLElement | null;
    }

    watch(
        () => [
            readQuery(options.query).focus,
            readQuery(options.query).taskId,
            readQuery(options.query).decisionId,
            readQuery(options.query).announcementId,
            readReady(options.ready),
        ],
        () => {
            if (halted) return;
            const ready = readReady(options.ready);
            if (ready && !lastReady) {
                void apply();
            } else if (!ready) {
                halted = false;
                void apply();
            }
            lastReady = ready;
        },
        { immediate: true },
    );

    onScopeDispose(clearHighlight);

    return { focusedId, highlightedId, apply, reset };
}
