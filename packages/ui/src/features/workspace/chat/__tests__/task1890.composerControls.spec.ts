import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

/**
 * task-1890 follow-up: the composer root was already `shrink-0`, but its control stack could still
 * grow past the viewport (recipient row + attachment previews + tool row + max-height textarea).
 * On 390×844 the bottom of the send button then fell outside the viewport even though the root
 * itself was not shrinking.
 *
 * jsdom has no layout engine, so this spec pins the structural bound rather than a fake rect:
 *  ① the root still cannot flex-shrink (the existing fix kept this);
 *  ② the control stack has a max height tied to the viewport, not a hard crop;
 *  ③ overflow is vertical-only (`overflow-y-auto`), never `overflow-hidden`;
 *  ④ the textarea keeps `max-h-[240px]`; the fix is not "shrink the type".
 */

const read = (relative: string): string => readFileSync(new URL(relative, import.meta.url), "utf8");

describe("task-1890 composer control-stack geometry", () => {
    it("bounds the control stack vertically instead of hiding the overflow", () => {
        const source = read("../components/InputArea.vue");
        const controls = source.slice(
            source.indexOf('data-testid="chat-composer-controls"') - 450,
            source.indexOf('data-testid="chat-composer-controls"') + 120,
        );
        expect(controls).toContain("max-h-[min(");
        expect(controls).toContain("overflow-y-auto");
        expect(controls).toContain("overscroll-contain");
        expect(controls).not.toContain("overflow-hidden");
    });

    it("keeps the composer root unshrinkable and the textarea's max height", () => {
        const source = read("../components/InputArea.vue");
        const templateStart = source.lastIndexOf("<template>");
        const marker = source.lastIndexOf('data-testid="chat-composer"');
        const root = source.slice(Math.max(templateStart, marker - 600), marker + 100);
        expect(root).toContain("shrink-0");
        expect(source).toContain("max-h-[240px]");
    });
});
