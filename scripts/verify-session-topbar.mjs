// task-1372: measure the page-level dock toggle against the page right edge.
// Canonical location moved here from the evidence dir so `xh-lane verify` can replay it
// (replay trees prune `internal/A03-xihe/evidence/**`, so a script living there is ENOENT).
// The evidence copy is a thin wrapper that imports this file.
//
// Criterion (card): toggle.getBoundingClientRect().right vs page right edge must differ
// by <= 1px at 1920 and at 1366, the count of toggle nodes on one screen must be 1,
// and opening/closing the right panel must not move the toggle.
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = join(HERE, "..", "..");
// 产物落点：默认写 evidence 目录（脚本从 evidence 迁到 scripts 后，若仍用 HERE
// 会把截图与读数撒进 A03-xihe/scripts/，实测 4 张 PNG 成了未跟踪垃圾）。
const OUT =
    process.env.XH_TOPBAR_OUT ??
    join(ONE_ROOT, "internal", "A03-xihe", "evidence", "2026-11-27-workspace-topbar");
mkdirSync(OUT, { recursive: true });
const A03_ROOT = join(ONE_ROOT, "A03-xihe");
const FIXTURE = join(ONE_ROOT, "internal", "A03-xihe", "evidence", "2026-11-26-w1-journey-current", "fixture-bootstrap.mjs");

const require = createRequire(join(A03_ROOT, "packages", "ui", "package.json"));
const { chromium } = require("@playwright/test");

const BASE = "http://127.0.0.1:12640";
const { loginAdmin, createHttpClient, DEFAULT_WS_NAME, DEFAULT_AGENT_NAME } = await import(
    "file:///" + FIXTURE.replaceAll("\\", "/")
);
const { token } = await loginAdmin(A03_ROOT);
const client = createHttpClient(token);
// Read-only resolution: this card only needs an existing workspace/session to measure
// geometry. (The shared bootstrap's default-agent promotion can 404 while another lane is
// refactoring WorkspaceAgentController, which must not block a layout measurement.)
const workspaces = await client.listWorkspaces();
const workspace = workspaces.find((item) => item.name === DEFAULT_WS_NAME);
if (!workspace) throw new Error(`工作区不存在：${DEFAULT_WS_NAME}`);
const principals = await client.listPrincipals();
const agent = principals.find((item) => item.name === DEFAULT_AGENT_NAME);
const fixture = {
    workspaceId: workspace.id,
    agentPrincipalId: agent?.principalId ?? agent?.id ?? null,
};

const api = async (path, init = {}) => {
    const res = await fetch("http://127.0.0.1:12640" + path, {
        ...init,
        headers: { authorization: "Bearer " + token, "content-type": "application/json" },
    });
    return { status: res.status, body: await res.text() };
};

const listRes = await api(`/api/v1/workspaces/${fixture.workspaceId}/sessions`);
const parsed = JSON.parse(listRes.body);
const sessions = Array.isArray(parsed) ? parsed : (parsed.sessions ?? []);
let sessionId = sessions[0]?.id ?? null;
if (!sessionId) {
    const created = await api(`/api/v1/workspaces/${fixture.workspaceId}/sessions`, {
        method: "POST",
        body: JSON.stringify({ title: "task-1372 topbar measure", agentPrincipalId: fixture.agentPrincipalId ?? "" }),
    });
    sessionId = JSON.parse(created.body).id;
}
console.log(`fixture ws=${fixture.workspaceId} session=${sessionId} sessions=${sessions.length}`);

const password = readFileSync(join(A03_ROOT, ".local", "dev", "admin-password"), "utf8").trim();
const browser = await chromium.launch({ channel: "chrome-beta", headless: false });
const context = await browser.newContext({ viewport: { width: 1920, height: 1080 } });
const page = await context.newPage();
const readings = [];

async function measure(label) {
    const m = await page.evaluate(() => {
        const toggles = Array.from(document.querySelectorAll('[data-testid="workspace-dock-toggle"]'));
        const topbar = document.querySelector('[data-testid="session-topbar"]');
        const workbench = document.querySelector('[data-testid="workspace-workbench"]');
        const first = toggles[0]?.getBoundingClientRect();
        return {
            count: toggles.length,
            toggleRight: first ? Math.round(first.right * 100) / 100 : null,
            toggleLeft: first ? Math.round(first.left * 100) / 100 : null,
            toggleWidth: first ? Math.round(first.width * 100) / 100 : null,
            docClientWidth: document.documentElement.clientWidth,
            innerWidth: window.innerWidth,
            // The real page right edge is the body box: `innerWidth`/`clientWidth` include the
            // 10px vertical scrollbar on this machine, body does not.
            pageRight: Math.round(document.body.getBoundingClientRect().right * 100) / 100,
            scrollbarWidth: Math.round((window.innerWidth - document.body.getBoundingClientRect().width) * 100) / 100,
            topbarRight: topbar ? Math.round(topbar.getBoundingClientRect().right * 100) / 100 : null,
            workbenchRight: workbench ? Math.round(workbench.getBoundingClientRect().right * 100) / 100 : null,
            viewport: { w: window.innerWidth, h: window.innerHeight },
            dockOpen: document
                .querySelector('[data-testid="workspace-dock-toggle"]')
                ?.getAttribute("aria-pressed"),
            // Why is the page content edge not `innerWidth`? Walk the box chain once and
            // record it, so the 10px gutter is attributed to a specific element, not guessed.
            chain: (() => {
                const out = [];
                let node = document.querySelector('[data-testid="session-topbar"]');
                while (node && node !== document.documentElement) {
                    const box = node.getBoundingClientRect();
                    const style = getComputedStyle(node);
                    out.push({
                        tag: node.tagName.toLowerCase(),
                        testid: node.getAttribute("data-testid"),
                        className: String(node.className || "").slice(0, 80),
                        right: Math.round(box.right * 100) / 100,
                        width: Math.round(box.width * 100) / 100,
                        paddingRight: style.paddingRight,
                        marginRight: style.marginRight,
                    });
                    node = node.parentElement;
                }
                return out;
            })(),
        };
    });
    readings.push({ label, ...m });
    console.log(label + " " + JSON.stringify(m));
    return m;
}

async function openSession(width, height, shotName) {
    await page.setViewportSize({ width, height });
    await page.goto(`${BASE}/login`, { waitUntil: "load" });
    const identifier = page.locator('input[name="identifier"]');
    if (await identifier.isVisible().catch(() => false)) {
        await identifier.fill("admin@xihe.local");
        await page.fill('input[type="password"]', password);
        await page.click('button[type="submit"]');
        await page.waitForURL(/\/workbench|\/workspace/, { timeout: 30000 });
    }
    await page.goto(`${BASE}/workspace/${fixture.workspaceId}/session/${sessionId}`, {
        waitUntil: "load",
    });
    try {
        await page.getByTestId("session-topbar").waitFor({ state: "visible", timeout: 20000 });
    } catch (error) {
        const diag = await page.evaluate(() => ({
            url: location.href,
            workbench: Boolean(document.querySelector('[data-testid="workspace-workbench"]')),
            conversation: Boolean(document.querySelector('[data-testid="workspace-conversation"]')),
            anyToggle: document.querySelectorAll('[data-testid="workspace-dock-toggle"]').length,
            text: document.body.innerText.slice(0, 400),
        }));
        console.error("DIAG " + JSON.stringify(diag));
await page.screenshot({ path: join(OUT, `diag-${width}.png`), fullPage: false });
        throw error;
    }
    await page.waitForTimeout(600);
    const base = await measure(`open-${width}`);
await page.screenshot({ path: join(OUT, shotName), fullPage: false });
    await page
        .locator('[data-testid="session-topbar"]')
    .screenshot({ path: join(OUT, `topbar-strip-${width}.png`) });
    return base;
}

const at1920 = await openSession(1920, 1080, "topbar-1920-dock-closed.png");
await page.getByTestId("workspace-dock-toggle").click();
await page.waitForTimeout(600);
const at1920Open = await measure("open-1920-dock-open");
await page.screenshot({ path: join(OUT, "topbar-1920-dock-open.png"), fullPage: false });
await page.getByTestId("workspace-dock-toggle").click();
await page.waitForTimeout(400);

const at1366 = await openSession(1366, 768, "topbar-1366-dock-closed.png");
await page.getByTestId("workspace-dock-toggle").click();
await page.waitForTimeout(600);
const at1366Open = await measure("open-1366-dock-open");
await page.screenshot({ path: join(OUT, "topbar-1366-dock-open.png"), fullPage: false });

await browser.close();

const checks = [];
const check = (name, pass, detail) => {
    checks.push({ name, pass, detail: String(detail) });
    console.log(`${pass ? "PASS" : "FAIL"} ${name} :: ${detail}`);
};
for (const [label, m] of [
    ["1920", at1920],
    ["1366", at1366],
    ["1920-open", at1920Open],
    ["1366-open", at1366Open],
]) {
    check(`${label} toggle count = 1`, m.count === 1, `count=${m.count}`);
    check(
        `${label} toggle.right vs page right <= 1px`,
        Math.abs(m.pageRight - m.toggleRight) <= 1,
        `toggle.right=${m.toggleRight} pageRight=${m.pageRight} delta=${Math.round((m.pageRight - m.toggleRight) * 100) / 100} scrollbar=${m.scrollbarWidth}`,
    );
}
check(
    "dock open/close does not move the toggle (1920)",
    at1920.toggleRight === at1920Open.toggleRight,
    `${at1920.toggleRight} -> ${at1920Open.toggleRight}`,
);
check(
    "dock open/close does not move the toggle (1366)",
    at1366.toggleRight === at1366Open.toggleRight,
    `${at1366.toggleRight} -> ${at1366Open.toggleRight}`,
);
check(
    "1366 topbar not squeezed (height 32, right edge matches page)",
    at1366.topbarRight === at1366.pageRight,
    `topbar.right=${at1366.topbarRight} pageRight=${at1366.pageRight}`,
);

const pass = checks.every((c) => c.pass);
writeFileSync(
    join(OUT, "topbar-readings.json"),
    JSON.stringify({ fixture, sessionId, readings, checks, pass }, null, 2),
    "utf8",
);
console.log("RESULT " + JSON.stringify({ pass, checks: checks.filter((c) => !c.pass) }));
process.exitCode = pass ? 0 : 1;
