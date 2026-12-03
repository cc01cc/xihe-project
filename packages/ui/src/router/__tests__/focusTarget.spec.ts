import { afterEach, describe, expect, it, vi } from "vitest";

import { clearRouteFocusHighlight, consumeRouteFocus } from "../focusTarget";

const SESSION = "11111111-1111-4111-8111-111111111111";

function sessionRow(): HTMLElement {
    const wrapper = document.createElement("div");
    wrapper.dataset.sessionId = SESSION;
    const item = document.createElement("div");
    item.dataset.testid = "session-item";
    item.tabIndex = 0;
    item.scrollIntoView = vi.fn<() => void>();
    item.focus = vi.fn<() => void>();
    wrapper.append(item);
    document.body.append(wrapper);
    return item;
}

afterEach(() => {
    clearRouteFocusHighlight();
    document.body.innerHTML = "";
    vi.useRealTimers();
});

describe("route session focus", () => {
    it("focuses and highlights the addressed session, then clears it after 3.2s", async () => {
        vi.useFakeTimers();
        const item = sessionRow();

        await consumeRouteFocus({
            name: "workbench-session",
            query: { focus: `session:${SESSION}` },
        } as never);

        expect(item.focus).toHaveBeenCalledTimes(1);
        expect(item.scrollIntoView).toHaveBeenCalledTimes(1);
        expect(item.dataset.routeFocusHighlight).toBe("true");
        expect(item.classList.contains("ring-2")).toBe(true);

        await vi.advanceTimersByTimeAsync(3199);
        expect(item.dataset.routeFocusHighlight).toBe("true");
        await vi.advanceTimersByTimeAsync(1);
        expect(item.dataset.routeFocusHighlight).toBeUndefined();
        expect(item.classList.contains("ring-2")).toBe(false);
    });

    it("leaves non-session focus targets to their owning surface", async () => {
        const item = sessionRow();
        await consumeRouteFocus({
            name: "workbench-session",
            query: { focus: "run:run-1" },
        } as never);
        expect(item.focus).not.toHaveBeenCalled();
        expect(item.dataset.routeFocusHighlight).toBeUndefined();
    });
});
