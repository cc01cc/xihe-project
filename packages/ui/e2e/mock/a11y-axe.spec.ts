// timeout-exempt: 4 个高风险面 × axe 两次稳定采样（LONG_TIMEOUT_MS 30 s 预算）。
/**
 * task-2083: test-only axe gate for four high-risk UI surfaces.
 *
 * This is deliberately a mock E2E gate, not a product dependency:
 *   - `@axe-core/playwright` is imported only from `e2e/mock` and never from `src`.
 *   - Existing aria snapshots / visual snapshots are untouched.
 *   - The baseline is read-only by default. Updating it requires the explicit
 *     `XIHE_A11Y_AXE_UPDATE_BASELINE=1` switch and a reviewed commit.
 *
 * Violation policy:
 *   - A rule/target pair that appears more often than the explicit baseline fails.
 *   - A new rule/target pair fails.
 *   - A missing pair is reported as resolved debt; the baseline can be tightened later.
 *
 * The scan is limited to WCAG A/AA tags. Best-practice rules are intentionally out of
 * scope so this gate stays a defect ratchet rather than a style discussion.
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { AxeBuilder } from "@axe-core/playwright";
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { LONG_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "task2083-session";
const AGENT_PRINCIPAL_ID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";

const AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"] as const;
const UPDATE_BASELINE = process.env.XIHE_A11Y_AXE_UPDATE_BASELINE === "1";
const BASELINE_DIR = path.resolve(import.meta.dirname, "a11y-axe-baseline");
const CURRENT_DIR = path.resolve(import.meta.dirname, "../../test-results/a11y-axe");

type AxeScan = Awaited<ReturnType<AxeBuilder["analyze"]>>;

interface BaselineEntry {
    id: string;
    impact: string;
    help: string;
    target: string;
}

interface BaselineDocument {
    task: "task-2083";
    face: string;
    label: string;
    selector: string;
    tool: "@axe-core/playwright";
    tags: string;
    violations: BaselineEntry[];
}

interface Face {
    id: string;
    label: string;
    url: string;
    selector: string;
    prepare: (page: Page) => Promise<void>;
    ready: (page: Page) => Promise<void>;
}

interface FaceReading {
    task: "task-2083";
    face: { id: string; label: string; url: string; selector: string };
    tool: "@axe-core/playwright";
    tags: string[];
    generatedAt: string;
    counts: { rules: number; nodes: number };
    violations: AxeScan["violations"];
}

async function bootWorkspaceShell(page: Page): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, {
        sessions: [
            {
                id: SESSION_ID,
                title: "a11y axe",
                agentPrincipalId: AGENT_PRINCIPAL_ID,
            },
        ],
        workspaceId: WORKSPACE_ID,
    });
}

async function serveMembersProjection(page: Page): Promise<void> {
    await page.route("**/api/v1/me/permissions", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: [],
                instancePermissions: [],
                workspaces: [
                    {
                        workspaceId: WORKSPACE_ID,
                        workspaceRole: "OWNER",
                        workspaceAdmin: true,
                        permissions: ["WRITE_WORKSPACE_CONTENT"],
                    },
                ],
            }),
        }),
    );
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/members**`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([
                {
                    userId: "user-1",
                    username: "owner",
                    email: "owner@example.test",
                    name: "Owner One",
                    role: "OWNER",
                    createdAt: "2026-01-01T00:00:00.000Z",
                },
            ]),
        }),
    );
}

const FACES: Face[] = [
    {
        id: "01-session-list",
        label: "会话列表",
        url: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        selector: '[data-testid="sidebar-session-list"]',
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("sidebar-session-list")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            await expect(page.getByTestId("session-item").first()).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "02-composer",
        label: "聊天 / composer",
        url: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        selector: '[data-testid="chat-composer"]',
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("chat-composer")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            await expect(page.getByTestId("chat-input")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "03-settings",
        label: "设置（Provider/模型）",
        url: "/settings/user/model-config",
        selector: '[data-testid="provider-hub"]',
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("provider-hub")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            await expect(page.getByTestId("provider-hub-connect")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "04-members",
        label: "成员页",
        url: `/workbench/${WORKSPACE_ID}/members`,
        selector: '[data-testid="workspace-members-page"]',
        prepare: async (page) => {
            await bootWorkspaceShell(page);
            await serveMembersProjection(page);
        },
        ready: async (page) => {
            await expect(page.getByTestId("workspace-members-page")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            await expect(page.getByTestId("workspace-members-table")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
];

function frameTarget(value: unknown): string {
    if (typeof value === "string") return value;
    if (Array.isArray(value)) return value.map(frameTarget).join(" >> ");
    return String(value);
}

function toBaselineEntries(scan: AxeScan): BaselineEntry[] {
    const entries: BaselineEntry[] = [];
    for (const violation of scan.violations) {
        for (const node of violation.nodes) {
            entries.push({
                id: violation.id,
                impact: violation.impact ?? "unknown",
                help: violation.help,
                target: frameTarget(node.target),
            });
        }
    }
    return entries.sort(
        (left, right) =>
            left.id.localeCompare(right.id) ||
            left.impact.localeCompare(right.impact) ||
            left.target.localeCompare(right.target),
    );
}

function fingerprint(entry: BaselineEntry): string {
    return `${entry.id}\u0000${entry.impact}\u0000${entry.target}`;
}

function countByFingerprint(entries: BaselineEntry[]): Map<string, number> {
    const counts = new Map<string, number>();
    for (const entry of entries) {
        const key = fingerprint(entry);
        counts.set(key, (counts.get(key) ?? 0) + 1);
    }
    return counts;
}

function entryByFingerprint(entries: BaselineEntry[]): Map<string, BaselineEntry> {
    return new Map(entries.map((entry) => [fingerprint(entry), entry]));
}

interface AxeDrift {
    added: BaselineEntry[];
    resolved: BaselineEntry[];
}

function diffEntries(baseline: BaselineEntry[], current: BaselineEntry[]): AxeDrift {
    const baselineCounts = countByFingerprint(baseline);
    const currentCounts = countByFingerprint(current);
    const entries = entryByFingerprint([...baseline, ...current]);
    const added: BaselineEntry[] = [];
    const resolved: BaselineEntry[] = [];

    for (const [key, count] of currentCounts) {
        const delta = count - (baselineCounts.get(key) ?? 0);
        const entry = entries.get(key);
        if (delta > 0 && entry) {
            for (let index = 0; index < delta; index += 1) added.push(entry);
        }
    }
    for (const [key, count] of baselineCounts) {
        const delta = count - (currentCounts.get(key) ?? 0);
        const entry = entries.get(key);
        if (delta > 0 && entry) {
            for (let index = 0; index < delta; index += 1) resolved.push(entry);
        }
    }
    return { added, resolved };
}

function formatEntries(entries: BaselineEntry[]): string {
    return entries
        .map(
            (entry) =>
                `- [${entry.impact}] ${entry.id} @ ${entry.target}${
                    entry.help ? ` — ${entry.help}` : ""
                }`,
        )
        .join("\n");
}

function writeJson(file: string, value: unknown): void {
    mkdirSync(path.dirname(file), { recursive: true });
    writeFileSync(file, `${JSON.stringify(value, null, 4)}\n`, "utf8");
}

function baselinePath(face: Face): string {
    return path.join(BASELINE_DIR, `${face.id}.json`);
}

function currentPath(face: Face): string {
    return path.join(CURRENT_DIR, `${face.id}.json`);
}

async function scanStable(page: Page, face: Face): Promise<AxeScan> {
    const holder: { scan: AxeScan | null } = { scan: null };
    let previous = "";
    await expect
        .poll(
            async () => {
                const scan = await new AxeBuilder({ page })
                    .include(face.selector)
                    .withTags([...AXE_TAGS])
                    .analyze();
                const signature = JSON.stringify(
                    scan.violations.map((violation) => ({
                        id: violation.id,
                        impact: violation.impact,
                        nodes: violation.nodes.map((node) => frameTarget(node.target)),
                    })),
                );
                const stable = signature === previous;
                if (stable) holder.scan = scan;
                previous = signature;
                return stable;
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [100, 200, 300, 500] },
        )
        .toBe(true);
    if (!holder.scan) throw new Error(`${face.label}: axe 扫描未稳定`);
    return holder.scan;
}

for (const face of FACES) {
    test(`task-2083 ${face.label} axe 扫描`, async ({ page }) => {
        await face.prepare(page);
        await page.goto(face.url);
        await face.ready(page);

        const scan = await scanStable(page, face);
        const entries = toBaselineEntries(scan);
        const reading: FaceReading = {
            task: "task-2083",
            face: {
                id: face.id,
                label: face.label,
                url: face.url,
                selector: face.selector,
            },
            tool: "@axe-core/playwright",
            tags: [...AXE_TAGS],
            generatedAt: new Date().toISOString(),
            counts: { rules: scan.violations.length, nodes: entries.length },
            violations: scan.violations,
        };
        writeJson(currentPath(face), reading);

        if (UPDATE_BASELINE) {
            writeJson(baselinePath(face), {
                task: "task-2083",
                face: face.id,
                label: face.label,
                selector: face.selector,
                tool: "@axe-core/playwright",
                tags: AXE_TAGS.join(","),
                violations: entries,
            } satisfies BaselineDocument);
            console.log(
                `[a11y-axe] face=${face.id} rules=${scan.violations.length} nodes=${entries.length} baseline=updated`,
            );
            return;
        }

        const baselineFile = baselinePath(face);
        expect(
            existsSync(baselineFile),
            `缺少 axe 基线 ${baselineFile}；先跑 XIHE_A11Y_AXE_UPDATE_BASELINE=1 生成并提交`,
        ).toBeTruthy();

        const baseline = JSON.parse(readFileSync(baselineFile, "utf8")) as BaselineDocument;
        const drift = diffEntries(baseline.violations, entries);
        console.log(
            `[a11y-axe] face=${face.id} rules=${scan.violations.length} nodes=${entries.length} added=${drift.added.length} resolved=${drift.resolved.length}`,
        );

        if (drift.resolved.length > 0) {
            console.log(
                `[a11y-axe] face=${face.id} 存量债务已减少，可在下次维护时收紧基线：\n${formatEntries(drift.resolved)}`,
            );
        }
        expect(
            formatEntries(drift.added),
            `task-2083 ${face.label} 出现新增 axe 违规（新规则/影响升级/节点增加）`,
        ).toBe("");
    });
}
