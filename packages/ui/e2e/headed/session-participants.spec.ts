// timeout-exempt: long E2E step(s); budget is LONG_TIMEOUT_MS (default 30 s)
import { mkdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { test, expect, type APIRequestContext } from "@playwright/test";
import { createSessionWithPrincipal } from "../real/helpers/agent-principal";
import { createDirectAttachWorkspace } from "../real/helpers/workspace";
import { CP_URL } from "../real/helpers/journey";
import { prepareConnection } from "../../../xihe-cli/prepare-agent-e2e-connection.mjs";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import { closeDockPanel, dockToggle, openDockPanel } from "../helpers/dock";
import {
    RUN_ID,
    RUN_DIR,
    SHOTS_DIR,
    GOLDPATH_EMAIL,
    GOLDPATH_PASSWORD,
    RECORDED_TESTIDS,
    steps,
    notCovered,
    consoleLog,
    failedTests,
    skippedTests,
    shot,
    recordNotCovered,
    attachPageDiagnostics,
    tokenOf,
    loginViaForm,
} from "./helpers/session-participants-setup";
import {
    resolveHeadedSessionBinding,
    headedApiToken,
    ensureWorkspace,
    ensureAgentPrincipal,
    participantsDiagnostics,
    rowOf,
} from "./helpers/session-participants-session";
import { spState } from "./helpers/session-participants-state";

/**
 * S2 的长准备链抽成可复用 helper —— 各场景**缺啥补啥**（幂等），
 * 而不是把 S2 当隐式 setup。`--grep S6` 单跑时模块状态为空，helper 会自建全套前置；
 * 全链跑时前置已就位，helper 直接短路返回（"自建"这一性质由幂等断言保证）。
 */
let connectionPrepared = false;
const CONNECTION_READY_TIMEOUT_MS = Number(process.env.XIHE_E2E_READY_TIMEOUT_MS ?? "30000"),
    CONNECTION_READY_POLL_MS = 500,
    /** 这些状态等多久都不会变 READY（CP 的 provider connection 状态枚举）。 */
    TERMINAL_CONNECTION_STATUS = new Set(["INVALID_CREDENTIALS", "UNREACHABLE", "DISABLED"]);

async function ensureConnectionReady(_token: string): Promise<void> {
    if (connectionPrepared) return;
    const prepareOptions = {
        "--cp": `http://127.0.0.1:${process.env.XIHE_CP_PORT ?? "12631"}`,
        "--workspace": spState.workspaceId,
        "--fake-llm-port": process.env.XIHE_FAKE_LLM_PORT ?? "",
        "--email": GOLDPATH_EMAIL,
        "--password-env": "XIHE_E2E_GOLDPATH_PASSWORD",
    };
    let prepared = await prepareConnection({ env: process.env, options: prepareOptions });
    let waitedMs = 0;
    while (prepared.status !== "READY") {
        const status = String(prepared.status ?? "unknown");
        expect(
            TERMINAL_CONNECTION_STATUS.has(status),
            `the prepared connection is in a terminal status (${status}); waiting cannot help`,
        ).toBe(false);
        expect(
            waitedMs,
            `the prepared connection was not READY within ${CONNECTION_READY_TIMEOUT_MS}ms ` +
                `(last status=${status}); override with XIHE_E2E_READY_TIMEOUT_MS`,
        ).toBeLessThan(CONNECTION_READY_TIMEOUT_MS);
        await new Promise((resolve) => setTimeout(resolve, CONNECTION_READY_POLL_MS));
        waitedMs += CONNECTION_READY_POLL_MS;
        prepared = await prepareConnection({ env: process.env, options: prepareOptions });
    }
    expect(prepared.status, "the prepared connection must be READY").toBe("READY");
    const again = await prepareConnection({ env: process.env, options: prepareOptions });
    expect(
        again.created,
        "prepareConnection must reuse an existing READY connection instead of creating a new one",
    ).toBe(false);
    connectionPrepared = true;
}

/** 缺两成员会话 ⇒ 自建：绑定 → 建会话（工作区路径）→ 归属/PRIMARY 播种断言 → 加 HUMAN。 */
async function ensureTwoMemberSession(request: APIRequestContext): Promise<void> {
    const token = await headedApiToken();
    await ensureWorkspace(request, token);
    await ensureAgentPrincipal(request, token);
    await ensureConnectionReady(token);
    if (spState.sessionId && spState.humanParticipantId) return;

    // API 裸建会话没有显式绑定 ⇒ agent dispatch 会 409 API_TYPE_REBIND_REQUIRED。
    // 绑定来源复用 CLI 的挑选口径（真实数据，不从配置猜）。
    const binding = await resolveHeadedSessionBinding(request, token);
    spState.sessionId = await createSessionWithPrincipal(
        request,
        { accessToken: token, workspaceId: spState.workspaceId },
        {
            principalId: spState.agentParticipantId,
            title: "Participants walkthrough",
            workspaceId: spState.workspaceId,
            binding,
        },
    );

    // 归属断言：会话必须落在本次自建的工作区里，而不是别处。
    const createdSession = await request.get(`${CP_URL}/api/v1/sessions/${spState.sessionId}`, {
        headers: { Authorization: `Bearer ${token}`, "X-Workspace-Id": spState.workspaceId },
    });
    expect(createdSession.status(), await createdSession.text()).toBe(200);
    expect(
        ((await createdSession.json()) as { workspaceId?: string }).workspaceId,
        "the session must live in the workspace this run created",
    ).toBe(spState.workspaceId);

    // CP 不变式：会话创建事务内必须播种**恰好一行** role=PRIMARY。
    // 失败信息必须指向 CP（控制面缺陷，不是 UI）。
    const seeded = await request.get(
        `${CP_URL}/api/v1/sessions/${spState.sessionId}/participants`,
        {
            headers: { Authorization: `Bearer ${token}`, "X-Workspace-Id": spState.workspaceId },
        },
    );
    expect(seeded.status(), await seeded.text()).toBe(200);
    const seededBody = (await seeded.json()) as {
        participants: Array<{ role: string; principalKind: string }>;
    };
    const seededPrimary = seededBody.participants.filter((item) => item.role === "PRIMARY");
    expect(
        seededPrimary.length,
        `PRIMARY seeding missing: session ${spState.sessionId} has ${seededBody.participants.length} participant(s) ` +
            `and ${seededPrimary.length} role=PRIMARY. CP must insert exactly one PRIMARY row inside the ` +
            `session-creation transaction (D23-13) — this is a control-plane defect, not a UI one.`,
    ).toBe(1);

    if (!spState.humanParticipantId) {
        // 用例自造状态：把当前用户作为 HUMAN MEMBER 加入会话（幂等：重复入口不再加）。
        const me = await request.get(`${CP_URL}/api/v1/auth/me`, {
            headers: { Authorization: `Bearer ${token}` },
        });
        expect(me.ok(), await me.text()).toBe(true);
        const { id: userId } = (await me.json()) as { id: string };
        const added = await request.post(
            `${CP_URL}/api/v1/sessions/${spState.sessionId}/participants`,
            {
                headers: {
                    Authorization: `Bearer ${token}`,
                    "X-Workspace-Id": spState.workspaceId,
                },
                data: { principalKind: "HUMAN", principalId: userId, role: "MEMBER" },
            },
        );
        expect(added.status(), await added.text()).toBe(201);
    }

    const roster = await request.get(
        `${CP_URL}/api/v1/sessions/${spState.sessionId}/participants`,
        {
            headers: { Authorization: `Bearer ${token}`, "X-Workspace-Id": spState.workspaceId },
        },
    );
    expect(roster.status(), await roster.text()).toBe(200);
    const rosterBody = (await roster.json()) as {
        participants: Array<{
            participantId: string;
            principalKind: string;
            displayName?: string;
        }>;
    };
    const human = rosterBody.participants.find((item) => item.principalKind === "HUMAN");
    const agent = rosterBody.participants.find((item) => item.principalKind === "AGENT");
    expect(human, "the session must contain the HUMAN member").toBeTruthy();
    expect(agent, "the session must contain the AGENT primary").toBeTruthy();
    spState.agentRowParticipantId = agent!.participantId;
    spState.agentDisplayName = agent!.displayName ?? "";
    spState.humanParticipantId = human!.participantId;
    spState.humanDisplayName = human!.displayName ?? "";
}
/** 诊断：面板没出现时，把"现在页面是什么状态"写进报错，而不是只报一句超时。 */

test.describe.configure({ mode: "serial", timeout: LONG_TIMEOUT_MS });

test.describe("PLAN-0623 有头走查：会话参与者 dock tab", () => {
    test.beforeAll(() => {
        mkdirSync(SHOTS_DIR, { recursive: true });
        expect(GOLDPATH_EMAIL, "the headed lane needs the bootstrap account").not.toBe("");
        expect(GOLDPATH_PASSWORD, "the headed lane needs the bootstrap password").not.toBe("");
    });

    test.beforeEach(({ page }) => {
        attachPageDiagnostics(page);
    });

    // Playwright **强制** hook 第一个参数用对象解构（普通标识符会被
    // "First argument must use the object destructuring pattern" 拒绝 —— 有头车道实测
    // 有头车道实测整个文件因此 0 用例收集）；空解构 `{}` 需要 no-empty-pattern 抑制注释。
    // eslint-disable-next-line no-empty-pattern
    test.afterEach(({}, testInfo) => {
        if (testInfo.status === "failed" || testInfo.status === "timedOut") {
            failedTests.push(`${testInfo.title} [${testInfo.status}]`);
        } else if (testInfo.status === "skipped") {
            skippedTests.push(testInfo.title);
        }
    });

    test.afterAll(() => {
        mkdirSync(RUN_DIR, { recursive: true });
        const pending = RECORDED_TESTIDS.filter((item) => item.status !== "asserted");
        writeFileSync(
            path.join(RUN_DIR, "report.json"),
            `${JSON.stringify(
                {
                    plan: "PLAN-0623",
                    milestone: "M1a 走查",
                    spec: "e2e/headed/session-participants.spec.ts",
                    runId: RUN_ID,
                    scenes: ["S1 dock tab", "S2 rows", "S3 mention", "S4 soft disable"],
                    steps,
                    notCovered,
                    failedTests,
                    skippedTests,
                    status:
                        failedTests.length > 0
                            ? "failed"
                            : skippedTests.length > 0 || notCovered.length > 0
                              ? "partial"
                              : "asserted",
                    expectedTestIds: {
                        total: RECORDED_TESTIDS.length,
                        asserted: RECORDED_TESTIDS.filter((item) => item.status === "asserted")
                            .length,
                        blocked: RECORDED_TESTIDS.filter((item) => item.status === "blocked")
                            .length,
                        pendingVerification: pending.length,
                        items: RECORDED_TESTIDS,
                    },
                },
                null,
                2,
            )}\n`,
            "utf8",
        );
        writeFileSync(
            path.join(RUN_DIR, "console-errors.log"),
            `${consoleLog.join("\n")}\n`,
            "utf8",
        );
    });

    test("S1@host 成员 tab 默认未选中；点工具栏开关后出现；无会话时空态文案是「选择会话」", async ({
        page,
        request,
    }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        const token = await tokenOf(page);
        // 用例**自建专属工作区**：不复用 workspaces[0]（共享栈上那里可能有别人留下的工作区
        // 和活动会话，会让"无会话空态"的前提不成立 —— 真机实测过）。
        const before = await request.get(`${CP_URL}/api/v1/workspaces`, {
            headers: { Authorization: `Bearer ${token}` },
        });
        expect(before.status(), await before.text()).toBe(200);
        const beforeIds = ((await before.json()) as Array<{ id: string }>).map((item) => item.id);

        spState.workspaceId = await createDirectAttachWorkspace(request, token);
        // 可验证的"确实自造"：新 id 不在创建前的列表里（声明与实现之间要有断言）。
        expect(
            beforeIds,
            "the spec must run in a workspace it created, not a leftover one",
        ).not.toContain(spState.workspaceId);

        await page.goto(`/workbench/${spState.workspaceId}`, { waitUntil: "load" });
        await expect(dockToggle(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 前提：自建工作区里**没有会话**（否则面板走"有会话"分支，无会话空态断言不成立）。
        // `workspace-create-session` 只在空态渲染（WorkspaceView.vue 的 v-else 分支）。
        await expect(
            page.getByTestId("workspace-create-session"),
            "a freshly created workspace must start with no open session",
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        expect(
            await page.getByTestId("chat-input").count(),
            "a freshly created workspace must not render a chat composer",
        ).toBe(0);

        // 默认未选中：持久化里没有 members（SSOT = xihe-layout-ws:<id>.dockTabs）
        const stored = await page.evaluate(
            (ws) => localStorage.getItem(`xihe-layout-ws:${ws}`),
            spState.workspaceId,
        );
        expect(stored ?? "").not.toContain("members");
        expect(
            await page.getByTestId("dock-tab-members").count(),
            "the members dock tab must not be open by default",
        ).toBe(0);

        await openDockPanel(page, "members");
        await expect(
            page.getByTestId("session-participants-panel"),
            await participantsDiagnostics(page),
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(page.getByTestId("dock-tab-members")).toHaveAttribute("aria-selected", "true");

        // 无会话：空态必须是"先选择一个会话"（不是"这个会话还没有参与者"）。
        const empty = page.getByTestId("participants-empty");
        await expect(empty).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(empty).toHaveText(/选择一个会话|Select a session/i);
        await shot(page, {
            id: "S1",
            name: "s1-members-tab-default-and-empty",
            assertion:
                "默认未选中 → 点工具栏开关后成员 tab 选中；无会话空态文案为「先选择一个会话」",
        });
    });

    test("S2@host 行渲染：AGENT 有来源+模型段，HUMAN 无模型段", async ({ page, request }) => {
        // S2 的长准备链（专属工作区 → agent principal → READY 连接 →
        // 显式绑定 → 建会话 → PRIMARY 播种断言 → 加 HUMAN → 捕获 id/displayName）
        // 已抽成 ensureTwoMemberSession（缺啥补啥、幂等）；S2 本体只负责渲染断言。
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);

        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(dockToggle(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await openDockPanel(page, "members");
        const panel = page.getByTestId("session-participants-panel");
        await expect(panel, await participantsDiagnostics(page)).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        const agentRow = page.locator(rowOf(spState.agentRowParticipantId));
        const humanRow = page.locator(rowOf(spState.humanParticipantId));
        await expect(agentRow).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(humanRow).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 主体类型徽标 / 会话角色徽标（源码：ParticipantRow.vue 的 data-* 属性）
        await expect(
            agentRow.getByTestId(`participant-kind-badge-${spState.agentRowParticipantId}`),
        ).toHaveAttribute("data-participant-kind", "AGENT");
        await expect(
            agentRow.getByTestId(`participant-role-badge-${spState.agentRowParticipantId}`),
        ).toHaveAttribute("data-session-role", "PRIMARY");
        await expect(
            humanRow.getByTestId(`participant-kind-badge-${spState.humanParticipantId}`),
        ).toHaveAttribute("data-participant-kind", "HUMAN");
        await expect(
            humanRow.getByTestId(`participant-role-badge-${spState.humanParticipantId}`),
        ).toHaveAttribute("data-session-role", "MEMBER");

        // 首字母头像非空（ParticipantRow.vue 的 initials computed）
        await expect(
            agentRow.getByTestId(`participant-initials-${spState.agentRowParticipantId}`),
        ).not.toBeEmpty();
        await expect(
            humanRow.getByTestId(`participant-initials-${spState.humanParticipantId}`),
        ).not.toBeEmpty();

        // 主体 tier/source 徽标不渲染（只保留 AGENT 的模型段）。
        expect(await page.locator("[data-testid^='participant-source-badge-']").count()).toBe(0);
        // 有值时**必须**渲染，且文本是"provider / model"（ParticipantRow.vue 的 modelIntent）：
        // 这条同时证明 ① 模型意图能存 ② 经 participants 视图传到 UI ③ 格式正确。
        await expect(
            agentRow.getByTestId(`participant-model-${spState.agentRowParticipantId}`),
        ).toHaveText(/mock\s*\/\s*gpt-5/);
        expect(
            await humanRow.getByTestId(`participant-model-${spState.humanParticipantId}`).count(),
            "a HUMAN participant has no model intent",
        ).toBe(0);

        await shot(page, {
            id: "S2",
            name: "s2-participant-rows",
            assertion:
                "主体 source 徽标已移除；AGENT 行有模型段，HUMAN 行无；两行都有首字母与角色徽标",
        });
    });

    test("S3@host 提及：输入框出现 @displayName，且没有发出 chat", async ({ page, request }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);
        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(dockToggle(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await openDockPanel(page, "members");
        await expect(page.getByTestId("session-participants-panel")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        const input = page.getByTestId("chat-input");
        await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        let chatPosts = 0;
        page.on("request", (req) => {
            if (new URL(req.url()).pathname === "/api/v1/chat" && req.method() === "POST") {
                chatPosts += 1;
            }
        });

        await page.getByTestId(`participant-mention-${spState.humanParticipantId}`).click();
        await expect(input).toHaveValue(
            new RegExp(
                `@${spState.humanDisplayName.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`)}`,
            ),
        );
        // 提及只改草稿：不许发出任何 chat 请求（代发要由用户显式发起，提及不做这件事）。
        expect(chatPosts, "mentioning must not send a message").toBe(0);

        await shot(page, {
            id: "S3",
            name: "s3-mention-inserted-into-draft",
            assertion: "点「提及」→ 草稿含 @displayName，且没有 POST /api/v1/chat",
        });
    });

    test("S5@host 代发：选候选发送 → 请求体带 asParticipantId", async ({ page, request }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);

        // 期望候选 = API 的归约结果（selfOwned 且未停用）；不猜 UI 自己算。
        const token = await headedApiToken();
        const listed = await request.get(
            `${CP_URL}/api/v1/sessions/${spState.sessionId}/participants`,
            {
                headers: {
                    Authorization: `Bearer ${token}`,
                    "X-Workspace-Id": spState.workspaceId,
                },
            },
        );
        expect(listed.status(), await listed.text()).toBe(200);
        const listedBody = (await listed.json()) as {
            participants: Array<{
                participantId: string;
                selfOwned?: boolean;
                disabledAt?: string | null;
            }>;
            capabilities: { speakAs?: boolean };
        };
        const expectedCandidates = listedBody.participants.filter(
            (item) => item.selfOwned === true && !item.disabledAt,
        );
        expect(
            expectedCandidates.length,
            "speakAs needs at least one self-owned, enabled participant (owner adds themselves in S2)",
        ).toBeGreaterThan(0);
        expect(listedBody.capabilities.speakAs, "owner must carry capabilities.speakAs").toBe(true);

        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // composer 只渲染 chat-input：「代发身份」入口（speak-as-bar / speak-as-select）不渲染，
        // 见 src/features/workspace/chat/components/InputArea.vue:1537-1542 的文档块。
        // 能力本身仍在 CP（下面 capabilities.speakAs 断言），但 asParticipantId 只由「发送（TO）」栏决定。
        expect(expectedCandidates.length).toBeGreaterThan(0);
        await expect(page.getByTestId("speak-as-bar")).toHaveCount(0);
        await expect(page.getByTestId("speak-as-select")).toHaveCount(0);

        await page.getByTestId("chat-input").fill("headed speak-as probe");
        const chatRequest = page.waitForRequest(
            (req) => new URL(req.url()).pathname === "/api/v1/chat" && req.method() === "POST",
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.getByTestId("chat-send-button").click();
        const sent = await chatRequest;
        const body = sent.postDataJSON() as { asParticipantId?: string; content?: string };
        // 未在 TO 栏显式指定 ⇒ 不得凭空代发（TO 栏填 asParticipantId 的覆盖由专门的代发 spec 负责）。
        expect(body.asParticipantId ?? null, "composer must not invent a 代发 identity").toBe(null);
        expect(body.content).toBe("headed speak-as probe");

        await shot(page, {
            id: "S5",
            name: "s5-speak-as-entry-retired",
            assertion:
                "speak-as 入口已退役（task-55）：composer 只渲染 chat-input；未指定 TO 时 body.asParticipantId 为空",
        });
    });
    test("S6@host @提及 HUMAN → 发送 → 该成员行出现未读 @N 徽标", async ({ page, request }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);
        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 用既有提及按钮插入（格式已由 S3 验证），再补一段可辨识文本。
        await openDockPanel(page, "members");
        await page
            .getByTestId("session-participants-panel")
            .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS });
        await page.getByTestId(`participant-mention-${spState.humanParticipantId}`).click();
        const input = page.getByTestId("chat-input");
        await expect(input).toHaveValue(
            new RegExp(
                `@${spState.humanDisplayName.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`)}`,
            ),
        );
        await input.fill(`@${spState.humanDisplayName} S6 mention probe`);
        expect(await input.inputValue(), "mention must be in the draft before send").toContain("@");

        const chatResponse = page.waitForResponse(
            (response) =>
                new URL(response.url()).pathname === "/api/v1/chat" &&
                response.request().method() === "POST",
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.getByTestId("chat-send-button").click();
        const answered = await chatResponse;
        expect(answered.status(), `mention send must be accepted (${await answered.text()})`).toBe(
            202,
        );

        // 面板的数据在打开那一刻加载 —— 发送后先关再开，让它重新拉取拿到新游标。
        // 面板入口只有开合图标 ⇒ 关 = 点该页签的关闭按钮，开 = 走「开合图标 → + → 选类型」。
        await closeDockPanel(page, "members");
        await expect(page.getByTestId("session-participants-panel")).toBeHidden({
            timeout: LONG_TIMEOUT_MS,
        });
        await openDockPanel(page, "members");
        await expect(page.getByTestId("session-participants-panel")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        // 派生未读 = notify 事件 − 读指针（无 mention_count 列）⇒ 未读徽标出现（只有 >0 才渲染）。
        const badge = page.getByTestId(`participant-mention-badge-${spState.humanParticipantId}`);
        await expect
            .poll(
                async () => {
                    const count = await badge.count();
                    if (count === 0) return { count, text: "" };
                    return { count, text: (await badge.textContent()) ?? "" };
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [500, 1000] },
            )
            .toEqual({ count: 1, text: expect.stringMatching(/^@/) });
        const text = await badge.textContent();
        const parsed = Number((text ?? "").replace("@", ""));
        expect(
            Number.isInteger(parsed) && parsed > 0,
            `badge must carry a positive count, got "${text}"`,
        ).toBe(true);

        await shot(page, {
            id: "S6",
            name: "s6-mention-badge-after-send",
            assertion:
                "@HUMAN 发出后重开面板：成员行出现 @N 未读徽标（服务端推进 cursor 的 UI 证据）",
        });
    });

    test("S7@host @提及 AGENT(respond=ALWAYS) → 发送 → agent 回复气泡出现", async ({
        page,
        request,
    }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);
        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        await openDockPanel(page, "members");
        await page
            .getByTestId("session-participants-panel")
            .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS });
        await page.getByTestId(`participant-mention-${spState.agentRowParticipantId}`).click();
        const input = page.getByTestId("chat-input");
        await expect(input).toHaveValue(
            new RegExp(
                `@${spState.agentDisplayName.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`)}`,
            ),
        );
        await input.fill(`@${spState.agentDisplayName} S7 fan-out probe`);

        const chatResponse = page.waitForResponse(
            (response) =>
                new URL(response.url()).pathname === "/api/v1/chat" &&
                response.request().method() === "POST",
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.getByTestId("chat-send-button").click();
        const answered = await chatResponse;
        expect(answered.status(), `mention send must be accepted (${await answered.text()})`).toBe(
            202,
        );

        // fan-out 串行触发 run：mock LLM 会 echo "response to: <用户内容>"。
        // 内容断言（hasText），不是 count>=1 —— S6 已让 PRIMARY 回过一个气泡，
        // 纯计数在 S7 的第一 tick 就恒真（"借来的绿"）。
        const s7Reply = page.locator(
            '[data-testid="message-item"][data-message-role="assistant"]',
            { hasText: "S7 fan-out" }, // mock echo 尾部截断（"probe"→"prob"），用截断稳定的前段
        );
        await expect
            .poll(async () => s7Reply.count(), {
                timeout: LONG_TIMEOUT_MS,
                intervals: [1000, 2000, 5000],
            })
            .toBeGreaterThanOrEqual(1);
        await expect(s7Reply.first(), "the agent reply bubble must render content").not.toBeEmpty();

        await shot(page, {
            id: "S7",
            name: "s7-agent-reply-bubble",
            assertion:
                "@AGENT(respond=ALWAYS) 发出后轮询到 assistant 气泡出现（串行 fan-out 触发 run 的证据）",
        });
    });
    test("S4@host 移除 = 两次点击 + soft disable：行仍在并带「已停用」", async ({
        page,
        request,
    }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);
        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });
        await expect(dockToggle(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await openDockPanel(page, "members");
        await expect(page.getByTestId("session-participants-panel")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        const remove = page.getByTestId(`participant-remove-${spState.humanParticipantId}`);
        await expect(remove).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(remove).toBeEnabled({ timeout: LONG_TIMEOUT_MS });

        const idle = (await remove.textContent()) ?? "";
        await remove.click();
        await expect(remove, "first click must switch into the confirm state").not.toHaveText(idle);
        await expect(remove).toHaveText(/再次点击|Confirm/i);

        const removal = page.waitForResponse(
            (response) =>
                new URL(response.url()).pathname ===
                    `/api/v1/sessions/${spState.sessionId}/participants/${spState.humanParticipantId}` &&
                response.request().method() === "DELETE",
        );
        await remove.click();
        const answered = await removal;
        expect([200, 204], await answered.text()).toContain(answered.status());

        // soft disable ⇒ 行不消失，出现「已停用」徽标。
        await expect(
            page.getByTestId(`participant-disabled-badge-${spState.humanParticipantId}`),
            "a soft-disabled participant must stay visible with its badge",
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        await shot(page, {
            id: "S4",
            name: "s4-soft-disabled-row",
            assertion: "两次点击移除 → DELETE 204 → 行仍在且出现「已停用」徽标（D23-26）",
        });
    });

    /**
     * 「@ typeahead 真栈键盘（↑↓ / Enter / Tab / Esc）+ 真栈发送」，断言面 UI + wire。
     * 键盘契约来自 `InputArea.vue:920-940`：ArrowDown/ArrowUp 移动
     * `triggerIndex`、Enter/Tab 选中插入、Escape 只关候选面（保留草稿）。
     */
    test("R4@host @ typeahead 键盘：↑↓ 移动 / Enter 插入 / Tab 插入 / Esc 关面保草稿 + 真栈发送", async ({
        page,
        request,
    }) => {
        await loginViaForm(page, GOLDPATH_EMAIL, GOLDPATH_PASSWORD);
        await ensureTwoMemberSession(request);
        await page.goto(`/workbench/${spState.workspaceId}/session/${spState.sessionId}`, {
            waitUntil: "load",
        });

        const input = page.getByTestId("chat-input");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // ① `@` 打开统一候选面（单个 listbox），默认选中第一项。
        await input.click();
        await input.fill("@");
        await expect(menu, "@ opens the unified candidate surface").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        const options = menu.getByRole("option");
        await expect(options.first(), "at least one @ candidate").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        const optionCount = await options.count();
        await expect(options.first()).toHaveAttribute("aria-selected", "true");

        // ② ↓ 移动选中项（只有 ≥2 个候选时才有意义；否则跳过移动断言并登记）。
        if (optionCount >= 2) {
            await input.press("ArrowDown");
            await expect(options.nth(1), "ArrowDown moves the selection").toHaveAttribute(
                "aria-selected",
                "true",
            );
            await expect(options.first()).toHaveAttribute("aria-selected", "false");
            await input.press("ArrowUp");
            await expect(options.first(), "ArrowUp moves it back").toHaveAttribute(
                "aria-selected",
                "true",
            );
        } else {
            recordNotCovered(
                "R4-arrow-move",
                "本次会话的 @ 候选只有 1 项，↑↓ 的选中位移无法真实观察到",
            );
        }

        // ③ Esc：只关候选面，草稿保留（不误发）。
        await input.press("Escape");
        await expect(menu, "Escape closes the candidate surface").toBeHidden({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(input, "Escape keeps the draft").toHaveValue("@");

        // ④ Tab：选中插入（草稿变成 `@<displayName> `）。
        await input.fill("@");
        await expect(menu).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await input.press("Tab");
        await expect(menu, "Tab closes the surface").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        const afterTab = await input.inputValue();
        expect(afterTab.length, "Tab inserts the candidate").toBeGreaterThan(1);
        expect(afterTab.startsWith("@")).toBe(true);

        // ⑤ Enter：同样插入（清空重来，避免叠加）。
        await input.fill("@");
        await expect(menu).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await input.press("Enter");
        await expect(menu, "Enter closes the surface").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        const afterEnter = await input.inputValue();
        expect(afterEnter.length, "Enter inserts the candidate").toBeGreaterThan(1);

        // ⑥ 真栈发送：草稿（含 @ 提及）→ POST /api/v1/chat 202，wire 里带着这条内容。
        const chatResponse = page.waitForResponse(
            (res) =>
                new URL(res.url()).pathname === "/api/v1/chat" && res.request().method() === "POST",
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.getByTestId("chat-send-button").click();
        const sent = await chatResponse;
        expect(sent.status(), "real send is accepted").toBe(202);
        const body = sent.request().postDataJSON() as { content?: string };
        expect(body.content ?? "", "wire content carries the inserted mention").toContain(
            afterEnter.trim(),
        );

        await shot(page, {
            id: "R4",
            name: "r4-typeahead-keyboard",
            assertion:
                "@ 候选面：↑↓ 移动 aria-selected、Enter/Tab 插入 @displayName、Esc 关面保草稿；" +
                "真栈发送 202 且 body.content 含插入的提及",
        });
    });

    test("not-covered 登记：403 态、「参与者为空」会话、代发被拒", () => {
        recordNotCovered(
            "participants-forbidden",
            "需要「无 view 权限」的第二个账号；headed 车道只有 bootstrap 账号，不假造账号 ⇒ 该态仅组件测试覆盖",
        );
        recordNotCovered(
            "participants-empty-none",
            "会话创建时必定带 PRIMARY（D23-13），无法造出「参与者为空」的会话 ⇒ 该态仅组件测试覆盖",
        );
        // 代发的拒绝分支：需要"owner 但不 selfOwned"或越权场景，单账号造不出；
        // UI 侧映射（PARTICIPANT_CAP_DENIED / PARTICIPANT_DISABLED → 本地化）由组件测试覆盖。
        recordNotCovered(
            "speakAs-denied-403",
            "PARTICIPANT_CAP_DENIED 需要越权/非 selfOwned 的会话场景，单 bootstrap 账号造不出；" +
                "不假造账号 ⇒ 本地化映射仅组件测试覆盖，服务端判定由 CP 单测覆盖",
        );
    });
});
