import { readdirSync, readFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { describe, expect, it } from "vitest";

/**
 * task-1804: the motion vocabulary is a product surface, not a per-component choice.
 *
 * The primitive already owns the only allowed `animate-spin`; everything else must use
 * `MotionStateIcon`/`LoadingSurface`/`StatusTransition`/`NewEntityFlash` or one of the
 * shared motion classes. This guard is intentionally a ratchet: task-1804 only migrates
 * workspace chat, so the remaining areas are listed with the reason they are still
 * pending. A new bare spinner outside those areas fails immediately.
 */

const SRC = resolve(process.cwd(), "src");
const BARE_SPIN = /(?<![\w-])animate-spin(?![\w-])/;

interface LegacyArea {
    prefix: string;
    reason: string;
}

const LEGACY_BARE_SPIN_AREAS: LegacyArea[] = [
    {
        prefix: "components/resources/",
        reason: "personal/workspace skill panels are a separate async-surface lane",
    },
    {
        prefix: "components/settings/",
        reason: "19 settings dialogs/rows still carry local submit spinners",
    },
    {
        prefix: "components/shared/",
        reason: "generic ConfirmModal should migrate with the shared primitives lane",
    },
    {
        prefix: "components/sidebar/",
        reason: "standalone-session dialog belongs to the navigation lane",
    },
    {
        prefix: "components/ui/",
        reason: "vendor Sonner keeps its upstream toast motion",
    },
    {
        prefix: "features/calendar/",
        reason: "calendar surface is owned by the calendar/product lane",
    },
    {
        prefix: "features/notifications/",
        reason: "notification decision-gap spinner is a follow-up surface migration",
    },
    {
        prefix: "features/org-members/",
        reason: "org-member admin dialogs are a follow-up surface migration",
    },
    {
        prefix: "features/workspace/",
        reason: "non-chat workspace panels (files/members/tasks/settings) are outside task-1804",
    },
    {
        prefix: "views/auth/",
        reason: "first-run onboarding owns its submit-state icons",
    },
    {
        prefix: "views/chat/",
        reason: "standalone chat shell is a separate surface from workspace chat",
    },
    {
        prefix: "views/settings/",
        reason: "settings pages (roles/tools/knowledge base) are a separate surface lane",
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
    .map(({ path }) => path);

function legacyReason(path: string): string | null {
    if (path.startsWith("features/workspace/chat/")) return null;
    if (path === "components/MotionStateIcon.vue") {
        return "the motion primitive owns the single animated spinner implementation";
    }
    return LEGACY_BARE_SPIN_AREAS.find((area) => path.startsWith(area.prefix))?.reason ?? null;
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

    it("does not allow a new bare animate-spin outside the recorded legacy areas", () => {
        const unknown = filesWithBareSpin.filter((path) => legacyReason(path) === null);
        expect(
            unknown,
            "use MotionStateIcon/LoadingSurface or add a reasoned legacy area before adding a spinner",
        ).toEqual([]);
    });

    it("keeps workspace chat fully migrated to the shared primitive", () => {
        expect(
            filesWithBareSpin.filter((path) => path.startsWith("features/workspace/chat/")),
        ).toEqual([]);
    });

    it("does not leave a stale legacy area after an area is fully migrated", () => {
        for (const area of LEGACY_BARE_SPIN_AREAS) {
            expect(
                filesWithBareSpin.some((path) => path.startsWith(area.prefix)),
                `${area.prefix} no longer has a bare spinner; remove its whitelist entry`,
            ).toBe(true);
        }
    });
});
