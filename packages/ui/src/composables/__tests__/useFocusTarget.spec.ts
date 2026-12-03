import { afterEach, describe, expect, it, vi } from "vitest";
import { effectScope, nextTick, ref } from "vue";

import { useFocusTarget } from "../useFocusTarget";

function mountTarget(id: string, selector = `[data-focus-id="${id}"]`) {
    const element = document.createElement("div");
    element.setAttribute("data-focus-id", id);
    document.body.append(element);
    element.scrollIntoView = vi.fn<() => void>();
    element.focus = vi.fn<() => void>();
    return { element, selector };
}

describe("useFocusTarget", () => {
    afterEach(() => {
        vi.useRealTimers();
    });

    it("applies a matching target once after data is ready", async () => {
        const query = ref<Record<string, unknown>>({ focus: "task:task-1" });
        const ready = ref(false);
        const applied: string[] = [];
        const { element, selector } = mountTarget("task-1");
        const scope = effectScope();
        const result = scope.run(() =>
            useFocusTarget({
                kind: "task",
                query: query as never,
                ready: ready as never,
                selector: () => selector,
                onApply: (id) => applied.push(id),
            }),
        )!;

        await nextTick();
        expect(result.focusedId.value).toBe("task-1");
        expect(element.focus).not.toHaveBeenCalled();

        ready.value = true;
        await nextTick();
        await new Promise((resolve) => setTimeout(resolve, 0));
        await result.apply();
        expect(element.scrollIntoView).toHaveBeenCalledTimes(1);
        expect(element.focus).toHaveBeenCalled();
        expect(applied).toEqual(["task-1"]);

        await result.apply();
        expect(element.focus).toHaveBeenCalledTimes(1);
        expect(result.highlightedId.value).toBe("task-1");
        scope.stop();
        element.remove();
    });

    it("ignores a target for a different page kind", async () => {
        const query = ref<Record<string, unknown>>({ focus: "decision:decision-1" });
        const ready = ref(true);
        const scope = effectScope();
        const result = scope.run(() =>
            useFocusTarget({
                kind: "task",
                query: query as never,
                ready: ready as never,
                selector: () => null,
            }),
        )!;
        await nextTick();
        await result.apply();
        expect(result.focusedId.value).toBeNull();
        scope.stop();
    });

    it("clears focus state through reset", async () => {
        const query = ref<Record<string, unknown>>({ decisionId: "decision-2" });
        const ready = ref(false);
        const scope = effectScope();
        const result = scope.run(() =>
            useFocusTarget({
                kind: "decision",
                query: query as never,
                ready: ready as never,
                selector: () => null,
            }),
        )!;
        await nextTick();
        expect(result.focusedId.value).toBe("decision-2");
        await result.apply();
        expect(result.focusedId.value).toBe("decision-2");
        result.reset();
        expect(result.focusedId.value).toBeNull();
        await result.apply();
        expect(result.focusedId.value).toBe("decision-2");
        scope.stop();
    });

    it("clears the transient highlight after 3.2 seconds", async () => {
        vi.useFakeTimers();
        const query = ref<Record<string, unknown>>({ focus: "task:task-3" });
        const ready = ref(true);
        const { element, selector } = mountTarget("task-3");
        const scope = effectScope();
        const result = scope.run(() =>
            useFocusTarget({
                kind: "task",
                query: query as never,
                ready: ready as never,
                selector: () => selector,
            }),
        )!;

        await result.apply();
        expect(result.highlightedId.value).toBe("task-3");

        await vi.advanceTimersByTimeAsync(3199);
        expect(result.highlightedId.value).toBe("task-3");
        await vi.advanceTimersByTimeAsync(1);
        expect(result.highlightedId.value).toBeNull();

        scope.stop();
        element.remove();
    });
});
