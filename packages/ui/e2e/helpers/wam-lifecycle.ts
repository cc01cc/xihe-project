/**
 * workspace-agent-management：模板/创建/绑定/上限/解绑生命周期（阶段一）。
 *
 * <p>由 `workspace-agent-management.spec.ts` 拆分而来（阶段函数 + 显式 ctx）。
 */
import type { APIRequestContext, Locator, Page, TestInfo } from "@playwright/test";
import type { JourneyContext } from "../real/helpers/journey-core";
import { expect } from "@playwright/test";
import { CP_URL, registerJourneyUser, seedPage } from "../real/helpers/journey";
import { ensureFakeUserProvider } from "../real/helpers/fake-provider";
import { seedUserGrantPermissions } from "../real/helpers/user-grants";
import { LONG_TIMEOUT_MS } from "../timeouts";
import { openAgentsPanel } from "./agents-panel";
import { seedUserAgentTemplate } from "../real/helpers/agent-template-fixture";
import {
    PROVIDER_SECRET_SENTINEL,
    TEMPLATE_PROMPT,
    queryIsolatedPostgres,
    refreshPanelCandidates,
    requireUuid,
} from "./wam-fixtures";

export interface AgentTemplateSummary {
    id: string;
    name: string;
    presetId?: string;
    toolMode?: string;
    provider?: string;
}

/** 生命周期阶段的跨阶段状态（显式字段，禁止 any）。 */
export interface WamLifecycleState {
    owner: JourneyContext;
    secondOwner: JourneyContext;
    actorUserId: string;
    workspaceA: string;
    workspaceB: string;
    pageErrors: string[];
    apiRequestFailures: string[];
    templatePanel: Locator;
    selectedTemplate: AgentTemplateSummary | undefined;
    templateId: string;
    principalId: string;
    principalSnapshot: Record<string, unknown>;
    baselinePermissions: Array<{ actionClass: string; resource?: string }>;
    historicalSessionId: string;
}

export async function runWorkspaceAgentLifecycle(
    page: Page,
    request: APIRequestContext,
    testInfo: TestInfo,
): Promise<WamLifecycleState> {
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
    const actorUserId = requireUuid(((await ownerMeResponse.json()) as { id: string }).id);
    const secondUserId = requireUuid(((await secondMeResponse.json()) as { id: string }).id);
    const workspaceA = requireUuid(owner.workspaceId),
        workspaceB = requireUuid(secondOwner.workspaceId);

    seedUserGrantPermissions(actorUserId, [
        { actionClass: "CREATE_ACCOUNT", resource: "*" },
        { actionClass: "CREATE_TEMPLATE", resource: "*" },
        { actionClass: "read", resource: "*" },
        { actionClass: "write", resource: "*" },
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceA },
    ]);
    seedUserGrantPermissions(secondUserId, [
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceB },
    ]);

    // owner 用户没有 provider connection / llm profile（`registerJourneyUser` 只建用户与 workspace），而
    // `POST /api/v1/sessions` 在解析不出可用 profile 时会 409 `LLM_PROFILE_CONFLICT`。
    // 这里用既有夹具补齐：**有** ready 连接 + **无** model intent ⇒ 开会话 201；
    // 无连接时才会 409/400 —— 阻塞点是连接/profile，不是 model intent。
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

    // `/settings/policy` 仍重定向，落点是实例层默认域页。
    await page.goto("/settings/policy", { waitUntil: "load" });
    await expect(page).toHaveURL(/\/settings\/instance\/llm-provider$/);
    await expect(page.locator('a[href="/settings/policy"]')).toHaveCount(0);
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("settings-policy-deep-link-redirect.png"),
    });
    await page.goto("/settings/user/agent-config", { waitUntil: "load" });
    const templatePanel = page.getByTestId("agent-config-panel");
    await expect(templatePanel).toBeVisible();

    // 设置页没有「新建角色/新建模板」表单（`agent-role-*` / `agent-template-*` 写面已摘除），
    // 只剩模板读面（表格/详情/编辑/版本/归档）。模板走 `POST /api/v1/agent-templates`，preset 行由隔离库
    // 直插（CP 无 preset 写面）。本用例的验收点仍是真栈模板+主体+绑定链路，故用夹具建模板，
    // 再在设置页读回同一行（下面重进设置页时面板会重新拉取列表）。
    await seedUserAgentTemplate(request, owner.headers, {
        userId: actorUserId,
        name: "Browser Workspace Reader",
        description: "Template created through Settings",
        systemPrompt: TEMPLATE_PROMPT,
        toolMode: "workspace",
        modelIntent: { provider: "openai", model: "e2e-model" },
        presetName: "Browser Reader",
        presetPermissions: [
            { actionClass: "read", resource: "src/*" },
            { actionClass: "write", resource: "*" },
        ],
    });
    await page.reload({ waitUntil: "load" });
    await expect(templatePanel.getByText("Browser Workspace Reader")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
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
    await expect(templatePanel.getByTestId(`agent-template-row-${templateId}`)).toContainText(
        "Browser Workspace Reader",
    );
    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("agent-template-created-in-settings.png"),
    });

    // 智能体面板入口 = 成员页 -> 智能体页签（工具栏没有入口）。
    await openAgentsPanel(page, { workspaceId: workspaceA, timeout: LONG_TIMEOUT_MS });
    const dialog = page.getByTestId("workspace-agent-management-dialog");
    await expect(dialog).toBeVisible();
    await expect(dialog.getByText("暂无活动会话")).toHaveCount(0);

    // ── 创建走**现役唯一用户门** ──────────────────────────────────────────────────────────
    // `WorkspaceAgentsPanel` 没有「新建主体」表单：`agent-principal-name` / `-template` /
    // `-create-form` / `-create` 四个 id 在 `src/**` 全 0 命中（「工作区只绑不建」）。
    // 现役创建门是 `POST /api/v1/agent-principals` + **空** `X-Workspace-Id`
    // （`AgentPrincipalController.java:149` 只要求 `isAuthenticated()`；
    // `AgentPrincipalService.requireCreationAction` 在无工作区上下文时
    // 走 `CREATE_OWN_AGENT`，`settingsIa.ts:627-631` 记该门 G4b 已关闭）。
    // `[实测]` 本卡探针：该调用 = **201**，回包 `origin=USER`，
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
        origin?: string;
        systemPrompt?: string;
    };
    expect(createdPrincipal.templateId).toBe(templateId);
    expect(createdPrincipal.templateName).toBe("Browser Workspace Reader");
    expect(createdPrincipal.origin, "用户门建出来的普通成员 origin=USER").toBe("USER");
    // 契约读数（**不是放宽断言**）：`systemPrompt` 是 `AgentPrincipalCreateView` 的
    // **required** 字段（`docs/api/openapi.yaml:8485`，投影实现 `AgentPrincipalWireView.java:62`
    // 从冻结快照取 `template_snapshot.systemPrompt`）。⇒
    // 「create 回包整体不得含模板提示词」在本链路**不可能成立**，
    // 且与落点无关（同一端点的回包，UI 按钮那条入口也一样会含）。
    // 判据 = 按契约**精确断言这个字段等于快照值**（含即证明回显读的是持久快照），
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
    // `agent-candidate-origin-<pid>` 断言来源是「用户创建」，不引入第二套归属轴。
    await refreshPanelCandidates(page, workspaceA);
    const candidateRow = page.getByTestId(`agent-candidate-${principalId}`);
    await expect(candidateRow).toContainText("T44PersistentAgent");
    await expect(candidateRow.getByTestId(`agent-candidate-origin-${principalId}`)).toContainText(
        "用户创建",
    );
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

    // 绑定走候选行的现役按钮（`agent-candidate-bind-<pid>`，
    // `WorkspaceAgentsPanel.vue:174` ⇒ `bindCandidate` ⇒ `PUT` **省略** permissions，
    // ⇒ CP 记 `capSource=baseline`）。绑定与显式上限是两次独立写入，
    // 不存在「绑定时顺手勾 cap」这一支。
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

    // 第一段上限读数（只读不写）：`startEditing` 按 CP 记的 `capSource` 回显
    // （baseline ⇒ 继承态），继承态**不渲染**逐原子勾选框（`AgentCapEditorSection.vue:188-196`；
    // 单测 `WorkspaceAgentsPanel.spec.ts:746` 钉住继承态里 `agent-cap-write` 不存在），
    // 所以绑定后不会立刻变成 `read@src/*`。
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
    // 提交前门（产品现状，如实钉住而不是绕过）：显式草稿由 `permissionsSnapshot`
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

    // 绑定期望账本的**基线点**在绑定动作之后。主体绑定授权预设会
    // 通过 `PresetGrantMaterializer` materialize `source='assigned'` 的 grants 行
    // （新写用 `GrantSources.ASSIGNED`）——这不是"改能力时偷偷发授权"。
    // 守卫语义不变：基线之后只做 UI 能力编辑，再比对账本必须逐字相同。
    const principalGrantsBefore = queryIsolatedPostgres(
        `SELECT source || ':' || permissions::text FROM grants ` +
            `WHERE subject_type = 'agent_principal' AND subject_id = '${principalId}'::uuid ORDER BY source`,
    );

    // 显式上限的**写入**走 API（UI 那条路被 actor-ceiling 门禁用，
    // 上方已如实钉住 disabled + 两态可分辨），写入仍是一次 PUT ⇒ `workspace_agent_cap_updated`
    // 计数保持 1（没有多造一条审计）。终态：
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
    // `GET /api/v1/workspaces/{id}/agents` 返回**冻结封套** `{agents:[…]}`。
    // 按封套解析，不做"数组/封套都兼容"的宽松解析——宽松解析会让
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

    // 真因是**夹具缺 provider 连接/profile**（不是产品缺陷，也不是 model intent）：
    // `registerJourneyUser` 只建用户与 workspace，不建 `provider-connections`，而 `POST /sessions`
    // 在解析不出可用 profile 时必 409 `LLM_PROFILE_CONFLICT`。三种读数：
    //   · 无连接 + 无 model intent ⇒ 409 LLM_PROFILE_CONFLICT
    //   · 无连接 + 有 model intent ⇒ 400 PROVIDER_REQUIRED（"有 intent"只是换了一道门）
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

    return {
        owner,
        secondOwner,
        actorUserId,
        workspaceA,
        workspaceB,
        pageErrors,
        apiRequestFailures,
        templatePanel,
        selectedTemplate,
        templateId,
        principalId,
        principalSnapshot,
        baselinePermissions,
        historicalSessionId,
    };
}
