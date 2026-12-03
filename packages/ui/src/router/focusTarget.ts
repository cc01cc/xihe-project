import { nextTick } from "vue";
import type { RouteLocationNormalized } from "vue-router";
import { FOCUS_HIGHLIGHT_MS } from "../composables/useFocusTarget";
import { parseFocusTarget } from "../lib/entityRoutes";

const SESSION_FOCUS_CLASSES = ["ring-2", "ring-primary/40", "ring-inset"] as const;
const FOCUS_READY_TIMEOUT_MS = 2000;

let highlighted: HTMLElement | null = null;
let clearTimer: ReturnType<typeof setTimeout> | null = null;
let generation = 0;

function clearDomHighlight(): void {
    if (clearTimer) {
        clearTimeout(clearTimer);
        clearTimer = null;
    }
    if (highlighted) {
        highlighted.classList.remove(...SESSION_FOCUS_CLASSES);
        delete highlighted.dataset.routeFocusHighlight;
        highlighted = null;
    }
}

export function clearRouteFocusHighlight(): void {
    generation += 1;
    clearDomHighlight();
}

function markHighlighted(element: HTMLElement): void {
    clearDomHighlight();
    highlighted = element;
    element.classList.add(...SESSION_FOCUS_CLASSES);
    element.dataset.routeFocusHighlight = "true";
    clearTimer = setTimeout(() => {
        clearDomHighlight();
    }, FOCUS_HIGHLIGHT_MS);
}

function findSessionItem(id: string): HTMLElement | null {
    if (typeof document === "undefined") return null;
    for (const row of document.querySelectorAll<HTMLElement>("[data-session-id]")) {
        if (row.dataset.sessionId !== id) continue;
        return row.querySelector<HTMLElement>('[data-testid="session-item"]');
    }
    return null;
}

function nextFrame(): Promise<void> {
    return new Promise((resolve) => {
        if (typeof window !== "undefined" && typeof window.requestAnimationFrame === "function") {
            window.requestAnimationFrame(() => resolve());
            return;
        }
        setTimeout(resolve, 16);
    });
}

/**
 * Session links land on the session page, so their focus target lives in the
 * persistent session list rather than in the routed chat column. Poll only
 * until the list row exists; no fixed startup delay is used.
 */
export async function consumeRouteFocus(to: RouteLocationNormalized): Promise<void> {
    const target = parseFocusTarget(to.query);
    if (
        target?.kind !== "session" ||
        (to.name !== "workbench-session" && to.name !== "standalone-chat")
    ) {
        clearRouteFocusHighlight();
        return;
    }

    const current = ++generation;
    clearDomHighlight();
    await nextTick();

    const deadline = performance.now() + FOCUS_READY_TIMEOUT_MS;
    for (;;) {
        if (current !== generation || performance.now() > deadline) return;
        const item = findSessionItem(target.id);
        if (item) {
            item.scrollIntoView?.({ block: "center" });
            item.focus?.({ preventScroll: true });
            markHighlighted(item);
            return;
        }
        await nextFrame();
    }
}
