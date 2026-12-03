import { readdirSync, readFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { describe, expect, it } from "vitest";

/**
 * task-1804: the motion vocabulary is a product surface, not a per-component choice.
 *
 * The primitive owns the only allowed product `animate-spin`; every production surface
 * must use `MotionStateIcon`/`LoadingSurface`/`StatusTransition`/`NewEntityFlash`.
 * Vendored Sonner is the sole explicit exception because its toast lifecycle is
 * upstream-owned and its spinner must keep the upstream markup contract. A new bare
 * spinner anywhere else fails immediately.
 */

const SRC = resolve(process.cwd(), "src");
const BARE_SPIN = /(?<![\w-])animate-spin(?![\w-])/;

interface BareSpinException {
    path: string;
    reason: string;
}

const BARE_SPIN_EXCEPTIONS: BareSpinException[] = [
    {
        path: "components/MotionStateIcon.vue",
        reason: "the motion primitive owns the single animated spinner implementation",
    },
    {
        path: "components/ui/sonner/Sonner.vue",
        reason: "vendored Sonner keeps its upstream toast lifecycle and loading markup",
    },
];

function productionFiles(dir: string): string[] {
    const collected: string[] = [];
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
        const absolute = join(dir, entry.name);
        if (entry.isDirectory()) {
            if (entry.name === "__tests__" || entry.name === "node_modules") continue;
            collected.push(...productionFiles(absolute));
            continue;
        }
        if (!/\.(vue|ts)$/.test(entry.name) || entry.name.endsWith(".spec.ts")) continue;
        collected.push(absolute);
    }
    return collected;
}

const files = productionFiles(SRC);
const relativePaths = files.map((file) => relative(SRC, file).replaceAll("\\", "/"));
const filesWithBareSpin = files
    .map((file, index) => ({
        path: relativePaths[index],
        source: readFileSync(file, "utf8"),
    }))
    .filter(({ source }) => BARE_SPIN.test(source))
    .map(({ path }) => path)
    .sort();

function exceptionReason(path: string): string | null {
    return BARE_SPIN_EXCEPTIONS.find((exception) => exception.path === path)?.reason ?? null;
}

describe("motion tokens", () => {
    it("keeps the shared motion vocabulary and its reduced-motion branch in main.css", () => {
        const css = readFileSync(join(SRC, "styles", "main.css"), "utf8");
        for (const selector of [
            ".motion-state-thinking",
            ".motion-state-running",
            ".motion-state-completed",
            ".motion-status-swap",
        ]) {
            expect(css, `${selector} must exist in main.css`).toContain(selector);
        }
        const reduceBlock = css.slice(css.lastIndexOf("@media (prefers-reduced-motion: reduce)"));
        for (const selector of [
            ".motion-state-thinking",
            ".motion-state-running",
            ".motion-state-completed",
            ".motion-status-swap",
        ]) {
            const start = reduceBlock.indexOf(selector);
            expect(start, `${selector} must stop under reduced motion`).toBeGreaterThanOrEqual(0);
            expect(reduceBlock.slice(start, reduceBlock.indexOf("}", start))).toContain(
                "animation: none",
            );
        }
    });

    it("does not allow a new bare animate-spin outside the explicit exceptions", () => {
        const unknown = filesWithBareSpin.filter((path) => exceptionReason(path) === null);
        expect(
            unknown,
            "use MotionStateIcon/LoadingSurface or add a reasoned exception before adding a spinner",
        ).toEqual([]);
    });

    it("keeps every production surface migrated except the primitive and vendored Sonner", () => {
        expect(filesWithBareSpin).toEqual([
            "components/MotionStateIcon.vue",
            "components/ui/sonner/Sonner.vue",
        ]);
    });

    it("does not leave a stale exception after its file no longer has a bare spinner", () => {
        for (const exception of BARE_SPIN_EXCEPTIONS) {
            expect(
                filesWithBareSpin.includes(exception.path),
                `${exception.path} no longer has a bare spinner; remove its exception`,
            ).toBe(true);
        }
    });
});
