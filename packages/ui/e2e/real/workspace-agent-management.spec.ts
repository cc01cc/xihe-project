// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { execFileSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { expect, test, type Page } from "@playwright/test";
import { isSessionCreateRequest } from "./helpers/agent-principal";
import { CP_URL, registerJourneyUser, seedPage } from "./helpers/journey";
import { ensureFakeUserProvider } from "./helpers/fake-provider";
import {
    replaceUserGrantPermissions,
    replaceWorkspaceRole,
    seedUserGrantPermissions,
} from "./helpers/user-grants";
import { LONG_TIMEOUT_MS } from "../timeouts";
import { chooseRekaOption } from "./helpers/reka-select";
import { openAgentsPanel } from "../helpers/agents-panel";

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const TEMPLATE_PROMPT = "Answer using only the scoped workspace material.";
const PROVIDER_SECRET_SENTINEL = "e2e-provider-secret-sentinel-0374";

test.describe.configure({ retries: 0 });

function queryIsolatedPostgres(sql: string): string {
    const container = process.env.XIHE_E2E_PG_CONTAINER,
        database = process.env.XIHE_E2E_PG_DATABASE;
    const user = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !user) {
        throw new Error(
            "isolated Postgres fixture metadata is unavailable; run through scripts/e2e-host.mjs",
        );
    }
    return execFileSync(
        process.platform === "win32" ? "docker.exe" : "docker",
        ["exec", container, "psql", "-X", "-A", "-t", "-U", user, "-d", database, "-c", sql],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    ).trim();
}

function requireUuid(value: string): string {
    if (!UUID_PATTERN.test(value))
        throw new Error("Expected a UUID for an isolated database fixture");
    return value;
}

function scalarCount(sql: string): number {
    const value = queryIsolatedPostgres(sql);
    if (!/^\d+$/.test(value)) throw new Error(`Expected a scalar count, received: ${value}`);
    return Number(value);
}

/**
 * task-1165：走**现役 UI 入口**重取候选区（`WorkspaceAgentsPanel.vue:193` 的
 * `workspace-agent-refresh` ⇒ `refreshAgentsAndCandidates()`，`useAgentsPanelList.ts:137-141`
 * 先读列表再读候选——候选去重依赖已绑定集合，绕开 UI 自己打 `?includeBindable=true`
 * 会读到「已绑却仍列为候选」的假状态，那不是产品给用户的读数）。
 */
async function refreshPanelCandidates(page: Page, workspaceId: string): Promise<void> {
    const candidatesPromise = page.waitForResponse(
        (response) =>
            new URL(response.url()).pathname === `/api/v1/workspaces/${workspaceId}/agents` &&
            new URL(response.url()).searchParams.get("includeBindable") === "true",
        { timeout: LONG_TIMEOUT_MS },
    );
    await page.getByTestId("workspace-agent-refresh").click();
    const response = await candidatesPromise;
    expect(response.status(), await response.text()).toBe(200);
}

test("@host V6 Workspace Agent management uses CP grants and persists isolated caps/audit", async ({
    page,
    request,
}, testInfo) => {
    const owner = await registerJourneyUser(request, "t44-agent-owner");
    const secondOwner = await registerJourneyUser(request, "t44-agent-second-owner");
    const ownerMeResponse = await request.get(`${CP_URL}/api/v1/auth/me`, {
        headers: owner.headers,
    });
    const secondMeResponse = await request.get(`${CP_URL}/api/v1/auth/me`, {
        headers: secondOwner.headers,
    });
    expect(ownerMeResponse.ok(), await ownerMeResponse.text()).toBe(true);
    expect(secondMeResponse.ok(), await secondMeResponse.text()).toBe(true);
    const ownerUserId = requireUuid(((await ownerMeResponse.json()) as { id: string }).id);
    const secondUserId = requireUuid(((await secondMeResponse.json()) as { id: string }).id);
    const workspaceA = requireUuid(owner.workspaceId),
        workspaceB = requireUuid(secondOwner.workspaceId);

    seedUserGrantPermissions(ownerUserId, [
        { actionClass: "CREATE_ACCOUNT", resource: "*" },
        { actionClass: "CREATE_TEMPLATE", resource: "*" },
        { actionClass: "read", resource: "*" },
        { actionClass: "write", resource: "*" },
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceA },
    ]);
    seedUserGrantPermissions(secondUserId, [
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceB },
    ]);

    // BL-343：本 spec 的 owner 用户此前**从未配置 provider connection / llm profile**，而
    // `POST /api/v1/sessions` 在解析不出可用 profile 时会 409 `LLM_PROFILE_CONFLICT`。
    // 用既有夹具补齐（`registerJourneyUser` 不做这一步，plan0670-* 系列都是显式补的）。
    // 实测依据（BL-346 探针）：**有** ready 连接 + **无** model intent ⇒ 开会话 201；
    // 无连接时才会 409/400 —— 所以阻塞点是连接/profile，不是 model intent。
    await ensureFakeUserProvider(request, {
        accessToken: owner.authToken,
        workspaceId: owner.workspaceId,
    });

    const pageErrors: string[] = [],
        apiRequestFailures: string[] = [];
    page.on("pageerror", (error) => pageErrors.push(error.message));
    page.on("requestfailed", (failedRequest) => {
        if (failedRequest.url().startsWith(CP_URL)) {
            apiRequestFailures.push(`${failedRequest.method()} ${failedRequest.url()}`);
        }
    });
    seedPage(page, owner);

    // PLAN-0752：`/settings/policy` 仍重定向，但落点从旧配置页改为实例层默认域页。
    await page.goto("/settings/policy", { waitUntil: "load" });
    await expect(page).toHaveURL(/\/settings\/instance\/llm-provider$/);
    await expect(page.locator('a[href="/settings/policy"]')).toHaveCount(0);
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("settings-policy-deep-link-redirect.png"),
    });
    await page.goto("/settings/user/agent-templates", { waitUntil: "load" });
    const templatePanel = page.getByTestId("agent-templates-panel");
    await expect(templatePanel).toBeVisible();

    await page.getByTestId("agent-role-name").fill("Browser Reader");
    await page.getByTestId("agent-role-add-permission").click();
    // BL-547（task-175）：权限动作是 reka Select（触发器为 button），选项文本 = 动作类名本身。
    await chooseRekaOption(page, page.getByTestId("agent-role-action-0"), /^read$/);
    await page.getByTestId("agent-role-resource-0").fill("src/*");
    await page.getByTestId("agent-role-add-permission").click();
    await chooseRekaOption(page, page.getByTestId("agent-role-action-1"), /^write$/);
    await page.getByTestId("agent-role-resource-1").fill("*");
    const roleWritePromise = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/config/user/agent-templates") &&
            response.request().method() === "PUT",
    );
    await page.getByTestId("agent-role-form").getByTestId("agent-role-save").click();
    expect((await roleWritePromise).status()).toBe(200);

    await page.getByTestId("agent-template-name").fill("Browser Workspace Reader");
    await page.getByTestId("agent-template-description").fill("Template created through Settings");
    await page.getByTestId("agent-template-prompt").fill(TEMPLATE_PROMPT);
    // afe3b304d（设置页术语第二批）起 tool-mode 选项渲染 i18n 文案
    // （`settings.agentTemplateToolModeWorkspace` = 「工作区工具」/「Workspace tools」，
    //  AgentTemplatesPanel.vue 的 SelectItem），不再是裸枚举值 `workspace`。
    await chooseRekaOption(
        page,
        page.getByTestId("agent-template-tool-mode"),
        /^(工作区工具|Workspace tools)$/,
    );
    await chooseRekaOption(page, page.getByTestId("agent-template-role"), "Browser Reader");
    await page.getByTestId("agent-template-provider").fill("openai");
    await page.getByTestId("agent-template-model").fill("e2e-model");
    const templateWritePromise = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/config/user/agent-templates") &&
            response.request().method() === "PUT",
    );
    await page.getByTestId("agent-template-form").getByTestId("agent-template-save").click();
    expect((await templateWritePromise).status()).toBe(200);

    const templatesResponse = await request.get(`${CP_URL}/api/v1/agent-templates?layer=user`, {
        headers: owner.headers,
    });
    expect(templatesResponse.status(), await templatesResponse.text()).toBe(200);
    const visibleTemplates = (await templatesResponse.json()) as {
        templates: Array<{
            id: string;
            name: string;
            presetId?: string;
            toolMode?: string;
            provider?: string;
        }>;
    };
    const visibleTemplatesJson = JSON.stringify(visibleTemplates);
    expect(visibleTemplatesJson).not.toContain(owner.authToken);
    expect(visibleTemplatesJson).not.toContain(PROVIDER_SECRET_SENTINEL);
    expect(visibleTemplatesJson).not.toMatch(/"(?:secret|token|apiKey|api_key|password)"/i);
    const selectedTemplate = visibleTemplates.templates.find(
        (template) => template.name === "Browser Workspace Reader",
    );
    expect(selectedTemplate).toBeDefined();
    // 先钉住 CP 真的下发了这些键：否则 `toMatchObject({presetId: undefined})` 在两边都缺键时
    // 会静默通过（卡面要求 1 第 3 段要防的假绿形态）。
    expect(typeof selectedTemplate!.presetId, "CP 必须下发 presetId").toBe("string");
    expect(selectedTemplate!.presetId, "presetId 不得为空").not.toBe("");
    expect(typeof selectedTemplate!.toolMode, "CP 必须下发 toolMode").toBe("string");
    expect(typeof selectedTemplate!.provider, "CP 必须下发 provider").toBe("string");
    const templateId = requireUuid(selectedTemplate!.id);
    await expect(templatePanel.getByTestId(`agent-template-${templateId}`)).toContainText(
        "Browser Workspace Reader",
    );
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("agent-template-created-in-settings.png"),
    });

    // task-134：智能体面板入口 = 成员页 -> 智能体页签（工具栏入口随 D-1538 退役）。
    await openAgentsPanel(page, { workspaceId: workspaceA, timeout: LONG_TIMEOUT_MS });
    const dialog = page.getByTestId("workspace-agent-management-dialog");
    await expect(dialog).toBeVisible();
    await expect(dialog.getByText("暂无活动会话")).toHaveCount(0);

    // ── task-1165（Lead 裁定 = A 案）：创建改走**现役唯一用户门** ──────────────────────────
    // 旧落点 `agent-principal-name` / `-template` / `-create-form` / `-create` 已随 task-928
    // （用户裁定 2026-11-24「工作区只绑不建」）从 `WorkspaceAgentsPanel` 整体摘除
    // ⇒ `[实测]` 四个 id 在 `src/**` 全 0 命中。现役创建门是
    // `POST /api/v1/agent-principals` + **空** `X-Workspace-Id`（`AgentPrincipalController.java:149`
    // 只要求 `isAuthenticated()`；`AgentPrincipalService.requireCreationAction` 在无工作区上下文时
    // 走 `CREATE_OWN_AGENT`，`settingsIa.ts:627-631` 记该门 G4b 已关闭）。
    // `[实测]` 本卡探针：该调用 = **201**，回包 `ownership=USER`、`ownerUserId=null`，
    // 审计 `agent_principal_created.details.authorizationAction = CREATE_OWN_AGENT`。
    // 断言强度不降：模板快照（toolMode/provider/model/presetId）改由下方 **durable 行**逐字段核，
    // 比旧表单的「渲染出来的文本」更接近真源；旧表单渲染断言删掉的部分由 `agent-candidate-*` 行补回。
    const createResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: { ...owner.headers, "X-Workspace-Id": "" },
        data: { name: "T44PersistentAgent", templateId },
    });
    expect(createResponse.status(), await createResponse.text()).toBe(201);
    const createdPrincipal = (await createResponse.json()) as {
        principalId: string;
        templateId?: string;
        templateName?: string;
        ownership?: string;
        ownerUserId?: string | null;
        systemPrompt?: string;
    };
    expect(createdPrincipal.templateId).toBe(templateId);
    expect(createdPrincipal.templateName).toBe("Browser Workspace Reader");
    expect(createdPrincipal.ownership, "用户门建出来的必须是 USER 层").toBe("USER");
    expect(createdPrincipal.ownerUserId ?? null, "G2=(b)：user 层行不写 owner").toBeNull();
    // task-1165 契约读数（**不是放宽断言**）：`systemPrompt` 自 task-974 / R35
    // （用户裁定 2026-11-24）起是 `AgentPrincipalCreateView` 的 **required** 字段
    // （`docs/api/openapi.yaml:8485`，投影实现 `AgentPrincipalWireView.java:62`
    // 从冻结快照取 `template_snapshot.systemPrompt`）。⇒ 旧断言
    // 「create 回包整体不得含模板提示词」今天在本链路**不可能成立**，
    // 且与落点无关（同一端点的回包，UI 按钮那条死落点也一样会含）。
    // 改法 = 按契约**精确断言这个字段等于快照值**（含即证明回显读的是持久快照），
    // 防泄露的判据仍留在它真正该在的两处：下方 `audit_logs.details` 与主机日志扫描
    // （两者仍逐条 `not.toContain(TEMPLATE_PROMPT)`，未削弱），
    // 凭证类哨兵在本回包上也仍然禁（下一行）。
    expect(
        createdPrincipal.systemPrompt,
        "create 回包必须回显冻结快照里的 persona（契约 required 字段）",
    ).toBe(TEMPLATE_PROMPT);
    const createdEcho = JSON.stringify(createdPrincipal);
    expect(createdEcho).not.toContain(owner.authToken);
    expect(createdEcho).not.toContain(PROVIDER_SECRET_SENTINEL);
    expect(createdEcho).not.toMatch(/"(?:secret|token|apiKey|api_key|password)"/i);
    const principalId = requireUuid(createdPrincipal.principalId);
    // 现役候选面：新建主体必须先作为**可绑候选**出现在工作区面板（旧 `unbound-agent-principal`
    // 区块的等价物 = `agent-candidates-list` 里的 `agent-candidate-<pid>` 行）。
    // `agent-candidate-ownership-<pid>` 断言的是「用户创建」而不是「平台」——
    // 这条同时钉住 task-1168 的产品口径：INSTANCE 行按构造不进候选池。
    await refreshPanelCandidates(page, workspaceA);
    const candidateRow = page.getByTestId(`agent-candidate-${principalId}`);
    await expect(candidateRow).toContainText("T44PersistentAgent");
    await expect(
        candidateRow.getByTestId(`agent-candidate-ownership-${principalId}`),
    ).toContainText("用户创建");
    await expect(candidateRow.getByTestId(`agent-candidate-bind-${principalId}`)).toBeEnabled();
    const principalSnapshotRaw = queryIsolatedPostgres(
        `SELECT template_snapshot::text FROM agent_principals WHERE id = '${principalId}'::uuid`,
    );
    const principalSnapshot = JSON.parse(principalSnapshotRaw) as Record<string, unknown>;
    expect(principalSnapshot).toMatchObject({
        templateId,
        templateName: "Browser Workspace Reader",
        presetId: selectedTemplate!.presetId,
        presetName: "Browser Reader",
        systemPrompt: TEMPLATE_PROMPT,
        toolMode: "workspace",
        provider: "openai",
        model: "e2e-model",
        permissions: [
            { actionClass: "read", resource: "src/*" },
            { actionClass: "write", resource: "*" },
        ],
    });
    expect(Object.keys(principalSnapshot).some((key) => /secret|token|api.?key/i.test(key))).toBe(
        false,
    );

    // task-1165：绑定走候选行的现役按钮（`agent-candidate-bind-<pid>`，
    // `WorkspaceAgentsPanel.vue:174` ⇒ `bindCandidate` ⇒ `PUT` **省略** permissions，
    // D-1109/47A ⇒ CP 记 `capSource=baseline`）。旧落点 `agent-principal-bind` 与
    // 「绑定时顺手勾 cap」这一支已随 task-928 的「只绑不建」消失：绑定与显式上限是两次独立写入。
    const bindResponsePromise = page.waitForResponse(
        (response) =>
            response.url().endsWith(`/api/v1/workspaces/${workspaceA}/agents/${principalId}`) &&
            response.request().method() === "PUT",
    );
    await page.getByTestId(`agent-candidate-bind-${principalId}`).click();
    const bindResponse = await bindResponsePromise;
    expect(bindResponse.status()).toBe(200);
    const boundBody = (await bindResponse.json()) as {
        capSource: string;
        permissions: Array<{ actionClass: string; resource?: string }>;
    };
    // 绑定的语义判据（本卡探针原文 = `capSource:"baseline"`）：省略 permissions ⇒ 继承角色基线，
    // 而不是「空上限」。旧 spec 把「绑定」与「read@src/*」合成一次写入，那个形态已不存在。
    expect(boundBody.capSource, "候选行绑定必须落 capSource=baseline（D-1109）").toBe("baseline");
    const baselinePermissions = boundBody.permissions;
    expect(
        baselinePermissions.length,
        `baseline 上限不该是空集：${JSON.stringify(baselinePermissions)}`,
    ).toBeGreaterThan(0);

    // task-1165（第一段上限读数，只读不写）：`startEditing` 按 CP 记的 `capSource` 回显
    // （baseline ⇒ 继承态），继承态**不渲染**逐原子勾选框（`AgentCapEditorSection.vue:188-196`；
    // 单测 `WorkspaceAgentsPanel.spec.ts:746` 钉住继承态里 `agent-cap-write` 不存在），
    // 所以「绑定后立刻就是 read@src/*」这个旧形态在产品里已经不成立。
    const bindingA = page.getByTestId(`workspace-agent-${principalId}`);
    await expect(bindingA).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(
        bindingA.locator(`[data-testid="workspace-agent-cap-source-${principalId}"]`),
    ).toHaveText("跟随角色基线");
    await bindingA.getByTestId(`workspace-agent-edit-cap-${principalId}`).click();
    await expect(
        bindingA.getByTestId(`workspace-agent-cap-inherit-hint-${principalId}`),
    ).toBeVisible();
    await expect(page.getByTestId("agent-cap-read")).toHaveCount(0);
    await bindingA.getByTestId(`workspace-agent-cap-mode-explicit-${principalId}`).click();
    // 两态可分辨的闭环：切显式态后勾选框必须出现（不是恒无，也不是恒有）。
    await expect(page.getByTestId("agent-cap-read")).toBeVisible();
    // task-928 的提交前门（产品现状，如实钉住而不是绕过）：显式草稿由 `permissionsSnapshot`
    // 播种（`useAgentsPanelCapability.ts:234`），继承来的 baseline 集合含有操作者自己**没有**的
    // 原子 ⇒ `capExceedsActorError` 非空 ⇒ 保存按钮 disabled（`AgentCapEditorSection.vue:367-371`）。
    // ⇒ 本用例的显式上限写入只能走 API（与 workspace B 的绑定同形）；UI 仍负责读回已存上限。
    await expect(bindingA.getByTestId(`workspace-agent-save-cap-${principalId}`)).toBeDisabled();
    // 退出编辑态：取消按钮无 testid（`AgentCapEditorSection.vue:358-363`），
    // 按 role+name 定位到**本行内**。判据用编辑态自己的控件消失来证明，
    // 而不是靠快照截图——`agent-cap-mode` 只在显式/继承编辑区里渲染。
    await bindingA.getByRole("button", { name: "取消" }).click();
    await expect(bindingA.getByTestId("agent-cap-mode")).toHaveCount(0);
    await expect(bindingA.getByTestId("workspace-agent-cap")).toBeVisible();

    const bindBResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceB}/agents/${principalId}`,
        {
            headers: secondOwner.headers,
            data: { permissions: [{ actionClass: "write", resource: "docs/*" }] },
        },
    );
    expect(bindBResponse.status(), await bindBResponse.text()).toBe(200);

    // BL-343：绑定期望账本的**基线点**必须移到绑定动作之后。PLAN-0651 D-174 起，主体绑定授权预设会
    // 通过 `PresetGrantMaterializer` materialize `source='assigned'` 的 grants 行（V186 起新写用 `GrantSources.ASSIGNED`）
    // ——这是新语义，不是"改能力时偷偷发授权"。原先在创建后就取基线，导致 `preset:` 行一出现就判红。
    // 守卫的原意（改能力不产生 grant 行）不变：基线之后只做 UI 能力编辑，再比对账本必须逐字相同。
    const principalGrantsBefore = queryIsolatedPostgres(
        `SELECT source || ':' || permissions::text FROM grants ` +
            `WHERE subject_type = 'agent_principal' AND subject_id = '${principalId}'::uuid ORDER BY source`,
    );

    // task-1165：显式上限的**写入**走 API（UI 那条路被 task-928 的 actor-ceiling 门禁用，
    // 已在上方如实钉住 disabled + 两态可分辨），写入仍是一次 PUT ⇒ `workspace_agent_cap_updated`
    // 计数保持 1（与旧用例等价，没有多造一条审计）。终态与旧用例逐字相同：
    // `read@src/*` + `write@reports/*`，之后由 UI 读回（不靠回包自证）。
    const capUpdateResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceA}/agents/${principalId}`,
        {
            headers: owner.headers,
            data: {
                permissions: [
                    { actionClass: "read", resource: "src/*" },
                    { actionClass: "write", resource: "reports/*" },
                ],
            },
        },
    );
    expect(capUpdateResponse.status(), await capUpdateResponse.text()).toBe(200);
    expect(
        ((await capUpdateResponse.json()) as { capSource: string }).capSource,
        "带 permissions 的 PUT 必须落 capSource=explicit",
    ).toBe("explicit");
    // 写后必须由 UI 重新读面才算「落库可见」：`endsWith("/agents")` 会同时匹配候选读面
    // （`/agents?includeBindable=true`），所以按 URL 尾部精确判别列表请求，并且等**响应**而非请求。
    const capReadBack = page.waitForResponse(
        (response) =>
            new URL(response.url()).pathname === `/api/v1/workspaces/${workspaceA}/agents` &&
            response.request().method() === "GET",
    );
    await page.getByTestId("workspace-agent-refresh").click();
    expect((await capReadBack).status()).toBe(200);
    await expect(bindingA).toContainText("reports/*");
    await expect(bindingA).toContainText("src/*");
    await expect(
        bindingA.locator(`[data-testid="workspace-agent-cap-source-${principalId}"]`),
    ).toHaveText("显式指定权限");
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("workspace-agent-cap-persisted.png"),
    });

    await page.getByTestId("workspace-agent-refresh").click();
    await expect(bindingA).toContainText("reports/*");
    const bindingBResponse = await request.get(`${CP_URL}/api/v1/workspaces/${workspaceB}/agents`, {
        headers: secondOwner.headers,
    });
    expect(bindingBResponse.status()).toBe(200);
    // BL-343：`GET /api/v1/workspaces/{id}/agents` 自 PLAN-0622 M1.2（`474c2153`）起返回**冻结封套**
    // `{agents:[…]}`（此前是裸数组）。按封套解析，不做"数组/封套都兼容"的宽松解析——宽松解析会让
    // 下次契约再变时又静默通过。
    const bindingBEnvelope = (await bindingBResponse.json()) as {
        agents: Array<{
            principalId: string;
            // 封套内成员的权限字段是 **`permissionsSnapshot`**（CP `WorkspaceAgentView` 的对外投影名，
            // 见 `AgentPrincipalService.listWorkspaceAgents`）。旧 spec 读的是 `permissions`——那是
            // **绑定请求体**的字段名，与列表响应体不同名，所以 `.permissions` 永远是 undefined。
            permissionsSnapshot: Array<{ actionClass: string; resource?: string }>;
        }>;
    };
    expect(Array.isArray(bindingBEnvelope.agents), "响应应为 {agents:[…]} 封套").toBe(true);
    const bindingB = bindingBEnvelope.agents.find((binding) => binding.principalId === principalId);
    expect(bindingB?.permissionsSnapshot).toEqual([
        { actionClass: "action:write", resource: "docs/*" },
    ]);
    const principalGrantsAfter = queryIsolatedPostgres(
        `SELECT source || ':' || permissions::text FROM grants ` +
            `WHERE subject_type = 'agent_principal' AND subject_id = '${principalId}'::uuid ORDER BY source`,
    );
    expect(principalGrantsAfter).toBe(principalGrantsBefore);

    await page.reload({ waitUntil: "load" });
    // 刷新后备注：成员页默认页签是「成员」，重新选「智能体」。
    await openAgentsPanel(page, { timeout: LONG_TIMEOUT_MS });
    const reloadedBinding = page.getByTestId(`workspace-agent-${principalId}`);
    await expect(reloadedBinding).toContainText("reports/*");

    // BL-343：这里曾经稳定红，真因是**夹具缺 provider 连接/profile**（不是产品缺陷，也不是 model intent）：
    // `registerJourneyUser` 只建用户与 workspace，不建 `provider-connections`，而 `POST /sessions`
    // 在解析不出可用 profile 时必 409 `LLM_PROFILE_CONFLICT`。实测（BL-346 探针，2026-11-06）：
    //   · 无连接 + 无 model intent ⇒ 409 LLM_PROFILE_CONFLICT
    //   · 无连接 + 有 model intent ⇒ 400 PROVIDER_REQUIRED（说明"有 intent"只是换了一道门）
    //   · **有** ready 连接 + **无** model intent ⇒ **201**（profile 从 user llm-provider 解析成功）
    // ⇒ 在测试前置里补 `ensureFakeUserProvider` 即可（见本 spec 开头），断言保持严格不变。
    const historicalSessionResponse = await request.post(`${CP_URL}/api/v1/sessions`, {
        headers: owner.headers,
        data: { title: "History before unbind", agentPrincipalId: principalId },
    });
    expect(historicalSessionResponse.status(), await historicalSessionResponse.text()).toBe(201);
    const historicalSession = (await historicalSessionResponse.json()) as { id: string };
    const historicalSessionId = requireUuid(historicalSession.id);

    const unbindButton = page.getByTestId(`workspace-agent-unbind-${principalId}`);
    await unbindButton.click();
    await expect(unbindButton).toContainText("再次点击确认解绑");
    const deleteResponsePromise = page.waitForResponse(
        (response) =>
            response.url().endsWith(`/api/v1/workspaces/${workspaceA}/agents/${principalId}`) &&
            response.request().method() === "DELETE",
    );
    await unbindButton.click();
    expect((await deleteResponsePromise).status()).toBe(204);
    // task-1165：旧的「解绑后面板显示`此工作区尚未绑定智能体`」在本链路**语义前提已失效**——
    // `[实测]` task-1015 / D-1935 起，工作区创建时系统会物化**默认名册**（隔离库读数：
    // 每个新工作区都有 `Lead` / `WorkerA` / `WorkerB` 三行 `workspace_agents`，
    // `cap_source=baseline`，审计 `authorizationAction=default-materialize`），
    // ⇒ `noBoundAgent` 那个整区空态对 journey 用户的工作区**永远不成立**
    // （`WorkspaceAgentsPanel.vue:234` 的 `agents.length === 0` 分支进不去）。
    // 这不是「断言太严」，是「旧断言要证的已不是这件事」⇒ 换成**更强**的现役判据：
    //   ① 被解绑的主体行必须从「已绑定」区消失（严格 `toHaveCount(0)`，作用域限定在本区）；
    //   ② 它必须**重新出现在候选区**且可再次绑定 —— 这才是「解绑真的生效」的正面证据，
    //      旧空态只能证明「整个区空了」，在新语义下既不可达也更弱。
    const agentPanel = page.getByTestId("workspace-agent-management-dialog");
    await expect(agentPanel.locator(`[data-testid="workspace-agent-${principalId}"]`)).toHaveCount(
        0,
    );
    await expect(agentPanel.getByTestId(`agent-candidate-${principalId}`)).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(agentPanel.getByTestId(`agent-candidate-bind-${principalId}`)).toBeEnabled();

    expect(
        scalarCount(
            `SELECT count(*) FROM workspace_agents WHERE principal_id = '${principalId}'::uuid AND workspace_id = '${workspaceA}'::uuid`,
        ),
    ).toBe(0);
    expect(
        scalarCount(
            `SELECT count(*) FROM workspace_agents WHERE principal_id = '${principalId}'::uuid AND workspace_id = '${workspaceB}'::uuid`,
        ),
    ).toBe(1);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'agent_principal_created' AND user_id = '${ownerUserId}'::uuid AND resource_id = '${principalId}'`,
        ),
    ).toBe(1);
    const principalAudit = JSON.parse(
        queryIsolatedPostgres(
            `SELECT details::text FROM audit_logs WHERE action = 'agent_principal_created' ` +
                `AND user_id = '${ownerUserId}'::uuid AND resource_id = '${principalId}'`,
        ),
    ) as Record<string, unknown>;
    // BL-343：D-174（`51d3fa95`）"create 单 workspace 授权路径"之后，创建主体命中的原子是
    // `MANAGE_WORKSPACE_AGENTS`（审计记录的是**实际授权原子**），不再是旧的 `CREATE_ACCOUNT`。
    // task-1165：本链路改走**用户门** ⇒ 审计里的实际授权原子是 `CREATE_OWN_AGENT`
    // （`AgentPrincipalService.requireCreationAction`：无工作区上下文 ⇒ CREATE_OWN_AGENT；
    // `[实测]` 本卡探针的 `agent_principal_created.details.authorizationAction` 原文即
    // `CREATE_OWN_AGENT`）。**这不是放宽**：审计仍钉「记录的是真正授权这次写入的原子」，
    // 只是那条原子在本链路下不是 `MANAGE_WORKSPACE_AGENTS`。
    // 若将来 task-1168 补回「实例主体 → 工作区」入口，应另加一条覆盖工作区门的 create 断言，
    // 而不是把本条改回去。
    expect(principalAudit).toMatchObject({
        authorizationAction: "CREATE_OWN_AGENT",
        templateId,
        permissions: [
            { actionClass: "action:read", resource: "src/*" },
            { actionClass: "action:write" },
        ],
    });
    expect(JSON.stringify(principalAudit)).not.toContain(TEMPLATE_PROMPT);
    expect(JSON.stringify(principalAudit)).not.toContain(PROVIDER_SECRET_SENTINEL);
    const templateAudit = queryIsolatedPostgres(
        `SELECT details::text FROM audit_logs WHERE action = 'agent_template_created' ` +
            `AND user_id = '${ownerUserId}'::uuid AND resource_id = '${templateId}'`,
    );
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'agent_template_created' ` +
                `AND user_id = '${ownerUserId}'::uuid AND resource_id = '${templateId}'`,
        ),
    ).toBe(1);
    const templateAuditDetails = JSON.parse(templateAudit) as Record<string, unknown>;
    expect(templateAuditDetails).toMatchObject({
        authorizationAction: "CREATE_TEMPLATE",
        layer: "user",
        changedKeys: ["templates"],
        templateId,
        presetId: selectedTemplate!.presetId,
        permissionDiff: [
            { actionClass: "read", resource: "src/*" },
            { actionClass: "write", resource: "*" },
        ],
    });
    expect(templateAudit).not.toContain(TEMPLATE_PROMPT);
    const templateConfigAudit = queryIsolatedPostgres(
        `SELECT new_value FROM config_audit WHERE layer = 'user' AND domain = 'agent-templates' ` +
            `AND config_key = 'templates' ORDER BY changed_at DESC LIMIT 1`,
    );
    expect(templateConfigAudit).toMatch(/^present:/);
    expect(templateConfigAudit).not.toContain(TEMPLATE_PROMPT);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'workspace_agent_bound' AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid AND resource_id = '${principalId}'`,
        ),
    ).toBe(1);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'workspace_agent_cap_updated' AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid AND resource_id = '${principalId}'`,
        ),
    ).toBe(1);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'workspace_agent_unbound' AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid AND resource_id = '${principalId}'`,
        ),
    ).toBe(1);
    const bindAudit = JSON.parse(
        queryIsolatedPostgres(
            `SELECT details::text FROM audit_logs WHERE action = 'workspace_agent_bound' ` +
                `AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid ` +
                `AND resource_id = '${principalId}'`,
        ),
    ) as Record<string, unknown>;
    expect(bindAudit).toMatchObject({
        authorizationAction: "MANAGE_WORKSPACE_AGENTS",
        principalId,
        permissionsBefore: [],
        // task-1165：绑定不再顺带上限 ⇒ `permissionsAfter` 是 CP 记的 **baseline 集合**
        // （探针原文：13 个 `action:*` 原子），不是旧断言的 `read@src/*`。
        // 值从**同一次 PUT 的回包**派生（硬编码 13 项就是下一次目录扩原子时烂掉的那类常量），
        // 但等值判断仍是严格 `toEqual`：审计写的必须与写面返回的逐字相同。
        permissionsAfter: baselinePermissions,
    });
    const capUpdateAudit = JSON.parse(
        queryIsolatedPostgres(
            `SELECT details::text FROM audit_logs WHERE action = 'workspace_agent_cap_updated' ` +
                `AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid ` +
                `AND resource_id = '${principalId}'`,
        ),
    ) as Record<string, unknown>;
    expect(capUpdateAudit).toMatchObject({
        authorizationAction: "MANAGE_WORKSPACE_AGENTS",
        principalId,
        capSourceBefore: "baseline",
        capSource: "explicit",
        permissionsBefore: baselinePermissions,
        permissionsAfter: [
            { actionClass: "action:read", resource: "src/*" },
            { actionClass: "action:write", resource: "reports/*" },
        ],
    });
    const unbindAudit = JSON.parse(
        queryIsolatedPostgres(
            `SELECT details::text FROM audit_logs WHERE action = 'workspace_agent_unbound' ` +
                `AND user_id = '${ownerUserId}'::uuid AND workspace_id = '${workspaceA}'::uuid ` +
                `AND resource_id = '${principalId}'`,
        ),
    ) as Record<string, unknown>;
    expect(unbindAudit).toMatchObject({
        authorizationAction: "MANAGE_WORKSPACE_AGENTS",
        principalId,
        permissionsBefore: [
            { actionClass: "action:read", resource: "src/*" },
            { actionClass: "action:write", resource: "reports/*" },
        ],
    });
    expect(unbindAudit).not.toHaveProperty("permissionsAfter");

    // BL-343：`workspace-agent-management-dialog` 已**不是弹窗**——`WorkspaceAgentsPanel.vue:980`
    // 的注释写明「relocation. It is now the panel body, not a modal」，所以旧 spec 那套
    // `modal-content` + `Close` 按钮 + 关闭后计数为 0 的路径已不存在。改按当前结构：离开该路由后
    // 面板随之消失，并仍**严格**断言它已不在（不是把断言删掉，只是换到正确的时机）。
    await page.goto("/settings/user/agent-templates", { waitUntil: "load" });
    await expect(page.getByTestId("workspace-agent-management-dialog")).toHaveCount(0);
    const deleteTemplateButton = page.getByTestId(`agent-template-delete-${templateId}`);
    await deleteTemplateButton.click();
    await expect(deleteTemplateButton).toContainText("再次点击确认删除");
    const deleteTemplateWritePromise = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/config/user/agent-templates") &&
            response.request().method() === "PUT",
    );
    await deleteTemplateButton.click();
    expect((await deleteTemplateWritePromise).status()).toBe(200);
    await expect(page.getByTestId(`agent-template-${templateId}`)).toHaveCount(0);
    const snapshotAfterTemplateDelete = JSON.parse(
        queryIsolatedPostgres(
            `SELECT template_snapshot::text FROM agent_principals WHERE id = '${principalId}'::uuid`,
        ),
    ) as Record<string, unknown>;
    expect(snapshotAfterTemplateDelete).toEqual(principalSnapshot);

    const e2eRunId = process.env.XIHE_E2E_RUN_ID;
    if (!e2eRunId) throw new Error("XIHE_E2E_RUN_ID is required for isolated log scanning");
    // BL-547（task-175）：runner 进程内重试会把 host root 改名为 <runId>-rN，原路径在重试轮
    // 直接 ENOENT。按基名匹配该 run 的全部轮次目录，每一轮的日志都扫（不削弱断言）。
    const runBase = e2eRunId.replace(/-r\d+$/, "");
    const hostRoot = resolve(process.cwd(), "../../.tmp/e2e-host");
    const logDirs = readdirSync(hostRoot)
        .filter(
            (d) =>
                d === runBase ||
                d === e2eRunId ||
                (d.startsWith(runBase) && /^-r\d+$/.test(d.slice(runBase.length))),
        )
        .map((d) => resolve(hostRoot, d, "logs"))
        .filter((d) => existsSync(d));
    expect(logDirs.length, `no log dirs for run ${e2eRunId} under ${hostRoot}`).toBeGreaterThan(0);
    const logFiles = logDirs.flatMap((d) =>
        readdirSync(d)
            .filter((file) => file.endsWith(".log"))
            .map((file) => resolve(d, file)),
    );
    expect(logFiles.length).toBeGreaterThan(0);
    for (const file of logFiles) {
        const content = readFileSync(file, "utf8");
        expect(content, `${file} leaked a template prompt`).not.toContain(TEMPLATE_PROMPT);
        expect(content, `${file} leaked an owner token`).not.toContain(owner.authToken);
        expect(content, `${file} leaked a second-owner token`).not.toContain(secondOwner.authToken);
        expect(content, `${file} leaked a provider secret`).not.toContain(PROVIDER_SECRET_SENTINEL);
    }

    // task-1165：旧判据「前端一条会话 POST 都不许发」已被 task-928 的用户裁定推翻——
    // `WorkspaceView.vue:393-396` 明写「前端**不得**本地判空后 return，默认链由 CP 解析，
    // 本地没有默认时传空串让 CP 决定」⇒ 打开新建会话**必然**发一次默认探测 POST。
    // 判据因此换成同样严格、但证的是现在这件事：
    //   ① 探测请求恰好一条（不得退化成多条重试）；
    //   ② CP 必须**明确拒绝**（400 + `INVALID_REQUEST` + 默认链文案），不接受 2xx 静默成功；
    //   ③ 该工作区不得因此落任何会话行（下面按 durable 表核）。
    const attemptedSessionPosts: string[] = [];
    const sessionPostResponses: Array<{ url: string; status: number; body: string }> = [];
    page.on("request", (outgoingRequest) => {
        if (isSessionCreateRequest(outgoingRequest.url(), outgoingRequest.method())) {
            attemptedSessionPosts.push(outgoingRequest.url());
        }
    });
    page.on("response", async (response) => {
        if (!isSessionCreateRequest(response.url(), response.request().method())) return;
        let body = "";
        try {
            body = await response.text();
        } catch {
            body = "(body unavailable)";
        }
        sessionPostResponses.push({ url: response.url(), status: response.status(), body });
    });
    const emptyBindingReload = page.waitForResponse(
        (response) =>
            response.url().endsWith(`/api/v1/workspaces/${workspaceA}/agents`) &&
            response.request().method() === "GET",
        { timeout: LONG_TIMEOUT_MS },
    );
    await page.goto(`/workspace/${workspaceA}?newChat=1`, { waitUntil: "load" });
    expect((await emptyBindingReload).status()).toBe(200);
    // task-1165：旧断言期望「此工作区尚未绑定智能体」，本链路拿不到它——不是落点灭失，是**产品新语义**：
    // task-1015 / D-1935 起工作区创建即物化默认名册（`Lead`/`WorkerA`/`WorkerB`），
    // 解绑本主体后工作区 A 仍有 3 条 `bound=true` 行 ⇒
    // `WorkspaceView.vue:401-403` 的 `bound? "all-disabled" : "none-bound"` 必然走
    // `all-disabled` ⇒ 文案变「已绑定的智能体已被禁用…」。
    // `[实测]` 但该分类与库内事实矛盾：隔离库 `agent_principals.disabled_at IS NULL`
    // 对 Lead/WorkerA/WorkerB/T44PersistentAgent **全部为 f**（读数
    // `internal/A03-xihe/evidence/2026-11-26-e2e-real-relocate/default-roster.txt`），
    // 没有任何主体被禁用，真实原因是「没有可用的默认主体」。
    // ⇒ 按本仓既有先例（`bl352-first-bind-loop.spec.ts` 用断言钉「产品缺口的存在性证明」）：
    // **这里如实断言当前文案**，它是缺陷存在的证据，不是「测试没写对」。
    // 产品把分类修成 `none-bound`/「无可用默认」后本条必须**同步改**，
    // 不许为了让它绿而放宽成两种文案都接受。缺陷已进 receipt.blockers（Lead → 新卡）。
    await expect(page.getByTestId("workspace-agent-unavailable-hint")).toContainText(
        "已绑定的智能体已被禁用，请在智能体管理中启用或绑定新的智能体",
    );
    expect(
        attemptedSessionPosts,
        `默认探测必须恰好一条，实到：${JSON.stringify(attemptedSessionPosts)}`,
    ).toHaveLength(1);
    expect(
        sessionPostResponses,
        `探测必须有响应读数，实到：${JSON.stringify(sessionPostResponses.map((r) => r.status))}`,
    ).toHaveLength(1);
    const probeResponse = sessionPostResponses[0]!;
    expect(probeResponse.status, probeResponse.body).toBe(400);
    expect(probeResponse.body).toContain("INVALID_REQUEST");
    expect(probeResponse.body).toContain("no usable default agent was resolved");
    expect(
        scalarCount(`SELECT count(*) FROM sessions WHERE workspace_id = '${workspaceA}'::uuid`),
        "默认探测不得在 workspaceA 落任何会话",
    ).toBe(0);
    // task-1165：CP 说「没有可用默认」后，UI 按 task-928 的回退链**必须**弹出手选对话框
    // （`WorkspaceView.vue:404-405` `showAgentSelection = true`，宿主 `BaseModal.vue:144-171`）。
    // 这一步过去被旧断言「一条 POST 都不许发」掩盖（那时前端本地判空直接 return，对话框不出现）；
    // 现在它是真实产品行为，必须正面断言，并且**关掉对话框**再往下走 ——
    // 否则 `modal-overlay` 会吃掉后续导航点击（本轮实测到的形态）。
    const agentPicker = page.getByTestId("modal-content");
    await expect(agentPicker).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(agentPicker.getByTestId("workspace-agent-principal-select")).toBeVisible();
    // 手选面列的是**已绑定**主体（默认名册的 Lead/WorkerA/WorkerB），不含被解绑的本主体 ——
    // 这条同时是「解绑确实撤销了该工作区资格」的 UI 侧读数。
    await expect(agentPicker.getByTestId("workspace-agent-picker-empty")).toHaveCount(0);
    await page.getByTestId("modal-close").click();
    await expect(page.getByTestId("modal-backdrop")).toHaveCount(0);

    // BL-554（2026-11-10 用户裁定；PLAN-0647 D-678 / PLAN-0689 A7 后的语义）：**不带工作区上下文**
    // 的会话创建是「纯对话会话」`sessions.workspace_id IS NULL`，它没有工作区绑定可校验 ⇒ 未绑定到
    // workspaceA 的 principal 也能创建（201），且会话**不落地**在该工作区。旧断言期望 403 是 PLAN-0647
    // 之前的语义残留（那时代理商会回落到默认工作区，同一请求实际是工作区的）。
    const unboundWorkspacelessAttempt = await request.post(`${CP_URL}/api/v1/sessions`, {
        headers: owner.headers,
        data: { title: "Workspaceless after unbind", agentPrincipalId: principalId },
    });
    expect(unboundWorkspacelessAttempt.status(), await unboundWorkspacelessAttempt.text()).toBe(
        201,
    );
    const workspacelessSession = (await unboundWorkspacelessAttempt.json()) as { id: string };
    const workspacelessSessionId = requireUuid(workspacelessSession.id);
    // 关键不变式：这条会话**不是** workspaceA 的会话 —— 否则未绑定主体就真的落地到了该工作区。
    expect(
        scalarCount(
            `SELECT count(*) FROM sessions WHERE id = '${workspacelessSessionId}'::uuid ` +
                `AND workspace_id IS NOT NULL`,
        ),
        "workspaceless session must not carry a workspace",
    ).toBe(0);
    // 工作区侧的真门（本条断言的真正对象）：**带** `X-Workspace-Id` 的同一请求必须 403 ——
    // `requireActiveWorkspaceBinding` 只认 workspace 作用域绑定（instance 角色绑定不构成工作区资格，
    // PLAN-0629 语义），解绑后 `workspace_agents` 行与 workspace 角色授权都已删除。
    const unboundWorkspaceAttempt = await request.post(`${CP_URL}/api/v1/sessions`, {
        headers: { ...owner.headers, "X-Workspace-Id": workspaceA },
        data: { title: "Must stay uncreated", agentPrincipalId: principalId },
    });
    expect(unboundWorkspaceAttempt.status(), await unboundWorkspaceAttempt.text()).toBe(403);
    // History kept: the pre-unbind session still resolves with the same PRIMARY.
    // PLAN-0689 A7 / V133：`sessions.agent_principal_id` 已被删除（V133:18 `DROP COLUMN`），会话
    // 身份改由 PRIMARY 参与者行承载 —— CP 的唯一读入口是
    // `SessionParticipantRepository.primaryPrincipalId` → `SessionViews.toView`，所以这里必须查同一张表，
    // 否则这条 case 会在 host lane 上抛 `column "agent_principal_id" does not exist`。
    // 计数仍等价于"会话数"：`uq_session_participants_primary`（V92:95-96）保证每个会话最多一行 PRIMARY，
    // `uq_session_participants_principal`（V92:90-91）保证每个 (session, principal) 最多一行。
    // 不额外过滤 `disabled_at`：view 侧的 PRIMARY 读路径同样不过滤，两处必须同口径（解绑只删
    // `workspace_agents` 绑定，不动 `session_participants`，历史行本来就该留着）。
    // PRIMARY 计数从 1 变 2：解绑前的历史会话 + 本次「纯对话」会话（BL-554 后者的
    // PRIMARY 由 `SessionService.createAgentSession` → `ensurePrimaryParticipant` 一同落库）。
    expect(
        scalarCount(
            `SELECT count(*) FROM session_participants ` +
                `WHERE principal_kind = 'AGENT' AND principal_id = '${principalId}'::uuid ` +
                `AND role = 'PRIMARY'`,
        ),
    ).toBe(2);
    // 但**没有一条**落在 workspaceA：未绑定主体不得在该工作区拥有会话（这是解绑的真正不变式）。
    expect(
        scalarCount(
            `SELECT count(*) FROM session_participants sp ` +
                `JOIN sessions s ON s.id = sp.session_id ` +
                `WHERE sp.principal_kind = 'AGENT' AND sp.principal_id = '${principalId}'::uuid ` +
                `AND sp.role = 'PRIMARY' AND s.workspace_id = '${workspaceA}'::uuid`,
        ),
        "unbound principal must hold no session in the workspace",
    ).toBe(0);
    const preservedHistory = await request.get(`${CP_URL}/api/v1/sessions/${historicalSessionId}`, {
        headers: owner.headers,
    });
    expect(preservedHistory.status()).toBe(200);
    expect(((await preservedHistory.json()) as { agentPrincipalId: string }).agentPrincipalId).toBe(
        principalId,
    );

    // ── PLAN-0610 W6/T6.1（2026-11-06 BL-343 校正）─────────────────────────────────────────────
    // create 与 bind 是**两个独立原子**，但方向与旧用例相反：
    //   · 建 agent principal 需要 **`MANAGE_WORKSPACE_AGENTS`（workspace 作用域、必须是具体 UUID）**；
    //     `AgentPrincipalService.requireCreationAction()` 注释写明这是 "the original default creation
    //     authorization"，即原始设计，不是后来收紧。
    //   · **实例级 `CREATE_ACCOUNT` 只接受 `resource:"*"`**（`PrincipalGrantActionCatalog`），管的是
    //     「建账号（用户）」，**不构成建工作区 agent 的授权**。
    // 旧用例假设「有 CREATE_ACCOUNT 就能建（201）、只是绑不了」，方向正好相反，故改写为**反向隔离**：
    //   ①④ 实例 CREATE_ACCOUNT + 工作区仅 WS_EDITOR ⇒ 建 = **403**，且错误指向 MANAGE_WORKSPACE_AGENTS；
    //   ②  工作区恢复 WS_OWNER（携带 MANAGE_WORKSPACE_AGENTS@该 ws）⇒ 建 = **201**；
    //   ③  保留「能建 ≠ 能绑」整组断言：用 ② 建出的主体，降级回 WS_EDITOR 后再绑 ⇒ 403 + 未绑定行仍在。
    // 注意：工作区角色只有 WS_OWNER / WS_EDITOR / WS_VIEWER，没有 WS_ADMIN（SystemGrantPresetCatalog）。
    replaceUserGrantPermissions(ownerUserId, [{ actionClass: "CREATE_ACCOUNT", resource: "*" }]);

    // ①/④ 实例级 CREATE_ACCOUNT 不足以建工作区 agent：WS_EDITOR 无 MANAGE_WORKSPACE_AGENTS ⇒ 403
    replaceWorkspaceRole(ownerUserId, workspaceA, "WS_EDITOR");
    await openAgentsPanel(page, { timeout: LONG_TIMEOUT_MS });
    // task-1165：UI 侧的「创建被拦」读数改按**现役 fail-closed 面**断言。
    // 旧落点 `agent-create-forbidden-hint` / `agent-principal-create`（禁用态）随 task-928 消失；
    // 现役形态是候选读面整请求 403 ⇒ `agent-candidates-forbidden`
    // （`WorkspaceAgentsPanel.vue:117`；`useAgentsPanelList.ts:124-129` 把 403 与
    // 「没有候选」分开：`forbidden` ≠ 空列表），且候选列表**不得**渲染 ⇒ 一个名字都不泄露
    // （CP 侧同判据：`listBindableCandidates` 在任何仓储读取之前先 `requireWorkspaceAgentManagement`）。
    const forbiddenPanel = page.getByTestId("workspace-agent-management-dialog");
    await expect(forbiddenPanel.getByTestId("agent-candidates-forbidden")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(forbiddenPanel.getByTestId("agent-candidates-list")).toHaveCount(0);
    await expect(forbiddenPanel.getByTestId("agent-candidates-empty")).toHaveCount(0);
    const deniedCreateResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: { ...owner.headers, "X-Workspace-Id": workspaceA },
        data: {
            name: "EditorWithCreateAccountCannotCreate",
            templateId,
        },
    });
    expect(deniedCreateResponse.status()).toBe(403);
    expect(await deniedCreateResponse.text()).toContain("MANAGE_WORKSPACE_AGENTS");
    // 该主体确实没被建出来（错误不是"建了但没绑"）
    expect(
        scalarCount(
            `SELECT count(*) FROM agent_principals WHERE name = 'EditorWithCreateAccountCannotCreate'`,
        ),
    ).toBe(0);

    // ② 恢复工作区管理权（WS_OWNER 携带 MANAGE_WORKSPACE_AGENTS@workspaceA）⇒ 建 = 201
    replaceWorkspaceRole(ownerUserId, workspaceA, "WS_OWNER");
    await openAgentsPanel(page, { workspaceId: workspaceA, timeout: LONG_TIMEOUT_MS });
    // task-779 正向对照保留，但换成现役两态：
    //   负态 = 403 时 `agent-candidates-forbidden` 在、列表不在（上面已钉）；
    //   正态 = 权限恢复后 forbidden 必须消失、候选列表必须真渲染出来。
    // 「工作区门」这一支今天只能由 API 触发（UI 已无创建入口，task-928），
    // 所以 create 走 API、能力读数走 UI —— 两条都必须有读数，不接受只留 API 那条。
    // task-1165 序因（本卡实测，不是落点灭失）：本用例前段已经按产品行为**删除**了
    // `Browser Workspace Reader`（`agent-template-delete` 的两步确认 + PUT 200 + 行消失，
    // 同时验证「主体快照不受模板删除影响」）⇒ 到这里再引用该 templateId，
    // CP 回答 404 `AGENT_TEMPLATE_NOT_FOUND`（原文见 evidence/after.txt）。
    // 旧用例感觉不到这一点，是因为它在更早的落点就红了，从没跑到这里。
    // 修法不是放宽：先**正面钉住**「已删模板不可再被引用」（404 + 未建行），
    // 再用无模板引用（CP `defaultSnapshot` 路径）证明本条真正要证的**工作区门**仍然放行。
    const staleTemplateResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: { ...owner.headers, "X-Workspace-Id": workspaceA },
        data: { name: "StaleTemplateCannotCreate", templateId },
    });
    expect(staleTemplateResponse.status(), await staleTemplateResponse.text()).toBe(404);
    expect(await staleTemplateResponse.text()).toContain("AGENT_TEMPLATE_NOT_FOUND");
    expect(
        scalarCount(
            `SELECT count(*) FROM agent_principals WHERE name = 'StaleTemplateCannotCreate'`,
        ),
        "404 不得留下半截主体",
    ).toBe(0);
    const createOnlyResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: { ...owner.headers, "X-Workspace-Id": workspaceA },
        data: { name: "CreatedButNotBindable" },
    });
    expect(createOnlyResponse.status(), await createOnlyResponse.text()).toBe(201);
    const unboundOnly = (await createOnlyResponse.json()) as {
        principalId: string;
        ownership?: string;
        templateId?: string | null;
    };
    expect(
        unboundOnly.templateId ?? null,
        "无模板引用 ⇒ 走 defaultSnapshot，templateId 必须为 null",
    ).toBeNull();
    const unboundOnlyId = requireUuid(unboundOnly.principalId);
    // 工作区门建出来的行仍是 USER 层（`createPrincipalFromTemplate` 的 ownership 参数），
    // 所以它必须进候选池 —— 这条同时是「forbidden 已消失」的正向读数。
    expect(unboundOnly.ownership, "workspace-tier create 仍落 USER 层").toBe("USER");
    const panelAfterRestore = page.getByTestId("workspace-agent-management-dialog");
    await expect(panelAfterRestore.getByTestId("agent-candidates-forbidden")).toHaveCount(0);
    await refreshPanelCandidates(page, workspaceA);
    const createdRow = panelAfterRestore.locator(
        `[data-testid="agent-candidate-${unboundOnlyId}"]`,
    );
    await expect(createdRow).toContainText("CreatedButNotBindable");
    await expect(createdRow.locator(`[data-testid^="agent-candidate-ownership-"]`)).toHaveText(
        /用户创建/,
    );
    await expect(
        createdRow.locator(`[data-testid="agent-candidate-bind-${unboundOnlyId}"]`),
    ).toBeEnabled();

    // ③ 能建 ≠ 能绑：降级回 WS_EDITOR 后再绑同一主体 ⇒ 403（绑定需要一次独立的原子授权）
    // 注：WS_EDITOR 在 UI 上不渲染「未绑定主体」的操作面（能力位驱动的只读态），所以这一步走 API
    // 打绑定接口——断言的对象是**授权门**（403 + 指向 MANAGE_WORKSPACE_AGENTS），不是渲染细节。
    replaceWorkspaceRole(ownerUserId, workspaceA, "WS_EDITOR");
    const bindDeniedResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceA}/agents/${unboundOnlyId}`,
        {
            headers: owner.headers,
            data: { permissions: [{ actionClass: "read", resource: "src/*" }] },
        },
    );
    expect(bindDeniedResponse.status()).toBe(403);
    expect(await bindDeniedResponse.text()).toContain("MANAGE_WORKSPACE_AGENTS");
    expect(
        scalarCount(
            `SELECT count(*) FROM workspace_agents WHERE principal_id = '${unboundOnlyId}'::uuid`,
        ),
    ).toBe(0);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action = 'agent_principal_created' AND user_id = '${ownerUserId}'::uuid AND resource_id = '${unboundOnlyId}'`,
        ),
    ).toBe(1);
    expect(
        scalarCount(
            `SELECT count(*) FROM audit_logs WHERE action LIKE 'workspace_agent\\_%' ESCAPE '\\' ` +
                `AND user_id = '${ownerUserId}'::uuid AND resource_id = '${unboundOnlyId}'`,
        ),
    ).toBe(0);

    // Restore the owner binding; the page must still be usable afterwards.
    replaceWorkspaceRole(ownerUserId, workspaceA, "WS_OWNER");

    expect(pageErrors).toEqual([]);
    expect(apiRequestFailures).toEqual([]);
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("workspace-agent-unbound.png"),
    });
});
