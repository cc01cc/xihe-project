import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

/**
 * task-1804: reduced motion is a computed-style contract, not a DOM-presence check.
 *
 * The old spec called `page.evaluate` and never asserted its return value, so it stayed
 * green even if every animation kept running. These probes use the exact production class
 * lists and read `getComputedStyle` after the stylesheet has loaded.
 */

interface MotionReading {
    animationName: string;
    animationDuration: string;
    animationIterationCount: string;
    transitionProperty: string;
    display: string;
    visibility: string;
    opacity: string;
}

type MotionReadings = Record<
    "running" | "thinking" | "completed" | "swap" | "flash" | "skeleton",
    MotionReading
>;

const PROBE_MARKUP = `
    <span data-motion-probe="running" class="size-3.5 motion-state-running animate-spin motion-reduce:animate-none"></span>
    <span data-motion-probe="thinking" class="size-3.5 motion-state-thinking"></span>
    <span data-motion-probe="completed" class="size-3.5 motion-state-completed"></span>
    <span data-motion-probe="swap" class="inline-block motion-status-swap"></span>
    <div data-motion-probe="flash" class="rounded-md transition-[background-color,box-shadow] duration-500 motion-reduce:transition-none"></div>
    <div data-motion-probe="skeleton" class="h-4 rounded bg-muted/50 animate-pulse motion-reduce:animate-none"></div>
`;

async function readMotion(page: Page): Promise<MotionReadings> {
    return page.evaluate((markup) => {
        const host = document.createElement("div");
        host.id = "task-1804-motion-probe";
        host.innerHTML = markup;
        document.body.appendChild(host);

        const readings: Record<string, MotionReading> = {};
        for (const element of host.querySelectorAll<HTMLElement>("[data-motion-probe]")) {
            const key = element.dataset.motionProbe;
            if (!key) continue;
            const style = getComputedStyle(element);
            readings[key] = {
                animationName: style.animationName,
                animationDuration: style.animationDuration,
                animationIterationCount: style.animationIterationCount,
                transitionProperty: style.transitionProperty,
                display: style.display,
                visibility: style.visibility,
                opacity: style.opacity,
            };
        }

        host.remove();
        return readings as MotionReadings;
    }, PROBE_MARKUP);
}

async function openStyledSurface(page: Page): Promise<void> {
    await page.goto("/settings/user/user-preference", { waitUntil: "load" });
    await expect(page.getByTestId("settings-color-mode-dark")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

test.describe("Accessibility — prefers-reduced-motion", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
    });

    test("motion tokens animate when the user allows motion", async ({ page }) => {
        await page.emulateMedia({ reducedMotion: "no-preference" });
        await openStyledSurface(page);

        const readings = await readMotion(page);

        expect(readings.running.animationName, "running icon spins").toBe("spin");
        expect(readings.running.animationDuration).toBe("1s");
        expect(readings.running.animationIterationCount).toBe("infinite");

        expect(readings.thinking.animationName, "thinking icon breathes").toBe(
            "motion-thinking-breathe",
        );
        expect(readings.thinking.animationIterationCount).toBe("infinite");

        expect(readings.completed.animationName, "completed settles once").toBe(
            "motion-completed-settle",
        );
        expect(readings.completed.animationIterationCount, "terminal state is not perpetual").toBe(
            "1",
        );

        expect(readings.swap.animationName, "status word crossfades").toBe("motion-status-swap");
        expect(readings.flash.transitionProperty, "new entity flash transitions").toContain(
            "background-color",
        );
        expect(readings.skeleton.animationName, "loading skeleton pulses").toBe("pulse");
    });

    test("reduced motion stops spin, breathe, swap and skeleton; terminal state stays static", async ({
        page,
    }) => {
        await page.emulateMedia({ reducedMotion: "reduce" });
        await openStyledSurface(page);

        const readings = await readMotion(page);

        for (const key of ["running", "thinking", "completed", "swap", "skeleton"] as const) {
            expect(readings[key].animationName, `${key} must not animate`).toBe("none");
        }
        expect(readings.completed.display, "terminal icon stays in layout").not.toBe("none");
        expect(readings.completed.visibility, "terminal icon stays visible").not.toBe("hidden");
        expect(Number(readings.completed.opacity), "terminal icon stays opaque").toBeGreaterThan(0);
        expect(readings.flash.transitionProperty, "new entity flash must not transition").toBe(
            "none",
        );
    });
});
