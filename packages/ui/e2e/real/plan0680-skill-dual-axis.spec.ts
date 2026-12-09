/**
 * PLAN-0680 M3 — 技能绑定双轴 真栈 spec（`@host`，J1/J2/J3）
 *
 * 冻结语义来源（lane 版，HEAD 84f1bff8）：
 *   `spec/agent/principal-workspace-binding.md:72-125`「技能绑定双轴（PLAN-0680 增补）」
 *     :86 档位由服务端派生：请求体带 scopeType/scopeId ⇒ 400 INVALID_REQUEST
 *     :88 同档唯一 ⇒ 409 SKILL_BINDING_EXISTS；跨档并存允许
 *     :92-94 解绑按行自身档位授权；workspace tier 删他工作区行或 instance 行 ⇒ 404 SKILL_BINDING_NOT_FOUND
 *     :98-100 W1 的 workspace 绑定行在 W2 注入中不出现；绑他工作区私有定义 ⇒ 404 SKILL_NOT_FOUND
 *     :102-105 workspace 轴只授本工作区原子
 *     :109-111 角色轴暂不开放：role_bindings workspace 行只作可达性/cap 输入
 *     :118 UI 徽标 testid `agent-skill-scope-{instance|workspace}`
 *
 * 写法参照：
 *   `bl355-cap-and-scope-matrix.spec.ts:82-141`（newIdentity / headers / provisionWorkspaceAgentPrincipal / 矩阵断言）
 *   `workspace-agent-management.spec.ts`（技能绑定管理面）
 *
 * 必须经 `scripts/e2e-host.mjs` 运行（依赖隔离栈与 `XIHE_E2E_*`）。本文件由 PLAN-0680 M3 落盘，
 * **窗口期才跑**；实施期不启动栈。
 *
 * 路由真值（已核实，`AgentPrincipalSkillBindingController`）：
 *   :40 `@RequestMapping("/api/v1/agent-principals/{principalId}/skills")`；`GET :54-56` /
 *   `POST :70-73` 均接受 `?workspaceId=`；`DELETE :96` 为 `.../skills/{bindingId}`。
 *   `POST` body 只允许 `skillId`（`BIND_KEYS :42`），多余键 ⇒ `:76-78` 抛 400 INVALID_REQUEST。
 *
 * 徽标真值：testid `agent-skill-scope-{instance|workspace}`（`WorkspaceAgentsPanel.vue:2124`）；
 *   i18n `workspace.agentSkillScopeWorkspace` / `workspace.agentSkillScopeInstance`，
 *   zh「工作区级」/「实例级」（`i18n/index.ts:485-486`），en「Workspace scope」/「Instance scope」（`:2893-2894`）。
 *   J9 宿主是 Workbench dock 的 agents tab 展开技能面板（rbacPrincipalId === principalId 分支，
 *   面板在 settings 路由不渲染）；入口照抄 PLAN-0667 M3（`agent-config-shots.spec.ts:57-61`）：
 *   工作台路由 → `workspace-toolbar-agents` 点击 → `agent-skills-toggle-<pid>` 展开。
 *   T3.3（r9 后）前置已内建：instance/workspace 两档技能定义各一 + 两档各绑一条（服务端派生档位）。
 */
import { expect, test, type APIRequestContext } from "@playwright/test";

import { ensureFakeUserProvider } from "./helpers/fake-provider";
import { provisionWorkspaceAgentPrincipal } from "./helpers/agent-principal";
import { CP_URL } from "./helpers/journey";
import { createDirectAttachWorkspace, ensureWorkspace } from "./helpers/workspace";

test.describe.configure({ retries: 0 });

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;

/** 技能绑定写入面（agent-principal 侧）。窗口期如与真实路由不符，只改这一处。 */
const SKILL_BINDING_PATH = (principalId: string, workspaceId: string): string =>
    `${CP_URL}/api/v1/agent-principals/${principalId}/skills?workspaceId=${workspaceId}`;

/**
 * 条目路由：binding id 必须在 path 里、workspaceId 在 query 里。
 * task-771 裁决（A03 `d268d1c4`）：把 id 拼到集合路由的 query 后面会被 Express/fastify
 * 当成 `workspaceId=ws/<uuid>`，集合路由无 DELETE ⇒ 405。正确形状是
 * `DELETE /agent-principals/{id}/skills/{bindingId}?workspaceId=<ws>` ⇒ 404 SKILL_BINDING_NOT_FOUND。
 */
const SKILL_BINDING_ITEM_PATH = (
    principalId: string,
    bindingId: string,
    workspaceId: string,
): string =>
    `${CP_URL}/api/v1/agent-principals/${principalId}/skills/${bindingId}?workspaceId=${workspaceId}`;

/** 技能清单（`bl355:143` 矩阵 B 已验证该端点与 `definitionScope` 参数）。 */
const SKILLS_PATH = (workspaceId: string, definitionScope: "instance" | "workspace"): string =>
    `${CP_URL}/api/v1/skills?definitionScope=${definitionScope}&workspaceId=${workspaceId}`;

interface Identity {
    email: string;
    userId: string;
    accessToken: string;
    workspaceId: string;
}

/** 注册 + 建 direct_attach 工作区 + fake provider（照抄 `bl355:82-108`）。 */
async function newIdentity(request: APIRequestContext, label: string): Promise<Identity> {
    const nonce = `${Date.now().toString(36)}${Math.floor(Math.random() * 1000)}`;
    const email = `${label}-${nonce}@test.com`;
    const password = process.env.XIHE_E2E_PASSWORD ?? "XhE2e!plan0680dual1";
    const registered = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email, password, name: `${label}${nonce}` },
    });
    expect(
        [200, 201],
        `注册应 2xx，实际 ${registered.status()}：${await registered.text()}`,
    ).toContain(registered.status());
    const body = (await registered.json()) as {
        id?: string;
        userId?: string;
        user?: { id?: string };
        accessToken: string;
    };
    const workspaceId = await ensureWorkspace(request, body.accessToken);
    await ensureFakeUserProvider(request, { accessToken: body.accessToken, workspaceId });
    const userId = body.id ?? body.userId ?? body.user?.id ?? "";
    expect(userId, "注册响应应带 userId").toMatch(UUID);
    return { email, userId, accessToken: body.accessToken, workspaceId };
}

function headersOf(identity: Identity): Record<string, string> {
    return {
        Authorization: `Bearer ${identity.accessToken}`,
        "Content-Type": "application/json",
        "X-Workspace-Id": identity.workspaceId,
    };
}

/**
 * 技能导入载荷的单点构造器（照抄 `plan0680-skill-tier-snapshot.spec.ts:198-206`，
 * 必填字段以 `SkillImportValidator` 为准；`trusted` 是原语 boolean，省略会 400）。
 */
function buildSkillItem(nonce: string, tag: "inst" | "ws") {
    return {
        name: `p0680-j9-${tag}-${nonce}`,
        sourcePath: `lab/p0680-j9-${tag}-${nonce}.md`,
        description: `PLAN-0680 J9 档位徽标探针（${tag} 档）`,
        body: `# p0680 j9 ${tag} ${nonce}\n用于验证 agent 技能档位徽标双语渲染。`,
        trusted: false,
    };
}

/** 导一个技能定义并取回 skillId（响应形状照抄 tier-snapshot：wire 字段是 `results[].skillId`）。 */
async function importSkill(
    request: APIRequestContext,
    identity: Identity,
    definitionScope: { type: "instance" } | { type: "workspace"; workspaceId: string },
    tag: "inst" | "ws",
): Promise<string> {
    const imported = await request.post(`${CP_URL}/api/v1/skills/import`, {
        headers: headersOf(identity),
        data: { definitionScope, skills: [buildSkillItem(Date.now().toString(36), tag)] },
    });
    const importedText = await imported.text();
    expect(
        [200, 201],
        `${tag} 档技能导入应 2xx，实际 ${imported.status()}：${importedText}`,
    ).toContain(imported.status());
    const importedBody = JSON.parse(importedText) as {
        results?: Array<{ skillId: string }>;
        rejected?: unknown[];
    };
    expect(importedBody.rejected ?? [], `${tag} 档导入不应有 rejected 行`).toEqual([]);
    const [skillId] = (importedBody.results ?? []).map((row) => row.skillId);
    expect(skillId, `${tag} 档导入响应应带 skillId`).toMatch(UUID);
    return skillId as string;
}

test("@host 0680-J1 跨工作区不生效：绑他工作区私有技能定义 ⇒ 404 SKILL_NOT_FOUND；本工作区私有定义可绑 201", async ({
    request,
}) => {
    const owner = await newIdentity(request, "p0680-j1");

    // 同一用户在另一个工作区里，作为「他工作区」。
    // task-770：`ensureWorkspace()` 返回第一个既有工作区，第二次调用仍是同一个 id；
    // 这里要的是“额外工作区”，必须显式创建，否则 not.toBe 必红。
    const otherWorkspaceId = await createDirectAttachWorkspace(request, owner.accessToken);
    expect(otherWorkspaceId).not.toBe(owner.workspaceId);

    const principalId = await provisionWorkspaceAgentPrincipal(
        request,
        { accessToken: owner.accessToken, workspaceId: owner.workspaceId },
        { name: `AgentJ1${Date.now().toString(36)}`, actions: ["read"] },
    );
    expect(principalId).toMatch(UUID);

    // 他工作区的私有技能定义：在 W 上下文里按「不存在」处理（:100）。
    // task-78：不再因「库里恰好没有资产」而 skip —— 先以他工作区为授权上下文导入一条
    // workspace 档定义（`headersOf` 取 identity.workspaceId，故传入覆盖 workspaceId 的身份），
    // 再用导入响应里的 skillId（wire 字段 `results[].skillId`，清单项同名字段）去绑。
    const foreignIdentity: Identity = { ...owner, workspaceId: otherWorkspaceId };
    const foreignSkillId = await importSkill(
        request,
        foreignIdentity,
        { type: "workspace", workspaceId: otherWorkspaceId },
        "ws",
    );
    const otherSkills = await request.get(SKILLS_PATH(otherWorkspaceId, "workspace"), {
        headers: { ...headersOf(owner), "X-Workspace-Id": otherWorkspaceId },
    });
    expect(otherSkills.status(), await otherSkills.text()).toBe(200);
    const otherItems =
        ((await otherSkills.json()) as { items?: Array<{ skillId: string }> }).items ?? [];
    expect(
        otherItems.map((row) => row.skillId),
        "刚导入的他工作区私有定义必须出现在该工作区清单里（否则下面的 404 断言无意义）",
    ).toContain(foreignSkillId);

    const foreignBind = await request.post(SKILL_BINDING_PATH(principalId, owner.workspaceId), {
        headers: headersOf(owner),
        data: { skillId: foreignSkillId },
    });
    const foreignText = await foreignBind.text();
    expect(
        foreignBind.status(),
        `绑他工作区私有定义应 404（不是 403/400），实际 ${foreignBind.status()}：${foreignText}`,
    ).toBe(404);
    expect(foreignText, `应命中 SKILL_NOT_FOUND，实际：${foreignText}`).toContain(
        "SKILL_NOT_FOUND",
    );

    // 本工作区私有定义可绑（:100 后半句）；无资产时跳过而非伪造
    // 本工作区私有定义可绑（:100 后半句）：同样先导入再绑，201 为硬断言（task-78 去掉 skip）。
    const ownSkillId = await importSkill(
        request,
        owner,
        { type: "workspace", workspaceId: owner.workspaceId },
        "ws",
    );
    const ownSkills = await request.get(SKILLS_PATH(owner.workspaceId, "workspace"), {
        headers: headersOf(owner),
    });
    expect(ownSkills.status(), await ownSkills.text()).toBe(200);
    const ownItems =
        ((await ownSkills.json()) as { items?: Array<{ skillId: string }> }).items ?? [];
    expect(
        ownItems.map((row) => row.skillId),
        "本工作区清单必须含刚导入的私有定义",
    ).toContain(ownSkillId);
    const ownBind = await request.post(SKILL_BINDING_PATH(principalId, owner.workspaceId), {
        headers: headersOf(owner),
        data: { skillId: ownSkillId },
    });
    expect(ownBind.status(), await ownBind.text()).toBe(201);
});

test("@host 0680-J2 解绑语义：按行自身档位授权，删他工作区行/instance 行 ⇒ 404 SKILL_BINDING_NOT_FOUND，不级联", async ({
    request,
}) => {
    const identity = await newIdentity(request, "p0680-j2");
    const headers = headersOf(identity);

    const principalId = await provisionWorkspaceAgentPrincipal(
        request,
        { accessToken: identity.accessToken, workspaceId: identity.workspaceId },
        { name: `AgentJ2${Date.now().toString(36)}`, actions: ["read"] },
    );
    expect(principalId).toMatch(UUID);

    // 解绑一个不存在的绑定行：workspace tier 下应与「行不存在」不可区分（:93 防跨工作区探测）
    const missing = await request.delete(
        SKILL_BINDING_ITEM_PATH(principalId, crypto.randomUUID(), identity.workspaceId),
        { headers },
    );
    const missingText = await missing.text();
    expect(
        missing.status(),
        `删不存在的绑定行应 404，实际 ${missing.status()}：${missingText}`,
    ).toBe(404);
    expect(missingText).toContain("SKILL_BINDING_NOT_FOUND");

    // 请求体带 scopeType/scopeId ⇒ 400 INVALID_REQUEST（:86 客户端不可指定档位）
    const withScope = await request.post(SKILL_BINDING_PATH(principalId, identity.workspaceId), {
        headers,
        data: {
            skillId: crypto.randomUUID(),
            scopeType: "workspace",
            scopeId: identity.workspaceId,
        },
    });
    const withScopeText = await withScope.text();
    expect(
        withScope.status(),
        `请求体带 scopeType/scopeId 应 400，实际 ${withScope.status()}：${withScopeText}`,
    ).toBe(400);
    // body 只允许 skillId（`BIND_KEYS = Set.of("skillId")`），多余键 ⇒ 400 INVALID_REQUEST
    expect(withScopeText, `应命中 INVALID_REQUEST，实际：${withScopeText}`).toContain(
        "INVALID_REQUEST",
    );
});

test("@host 0680-J3 角色轴仍单轴：只开技能轴，角色绑定面维持 instance 派生 + cap 天花板", async ({
    request,
}) => {
    const identity = await newIdentity(request, "p0680-j3");
    const headers = headersOf(identity);

    const principalId = await provisionWorkspaceAgentPrincipal(
        request,
        { accessToken: identity.accessToken, workspaceId: identity.workspaceId },
        { name: `AgentJ3${Date.now().toString(36)}`, actions: ["read"] },
    );
    expect(principalId).toMatch(UUID);

    // 角色绑定面传 workspace 轴：按冻结文本 :109-111，角色轴不应因技能双轴而打开额外档位
    const roleBind = await request.post(
        `${CP_URL}/api/v1/agent-principals/${principalId}/presets?workspaceId=${identity.workspaceId}`,
        { headers, data: { presetId: crypto.randomUUID() } },
    );
    const text = await roleBind.text();
    // 不臆造新码：只断言「不因双轴而返回 201 成功」
    expect(
        roleBind.status(),
        `角色轴未开放，绑不存在的角色不应 2xx，实际 ${roleBind.status()}：${text}`,
    ).not.toBe(201);
    // 既有语义（`bl355:137-138` 实测）下无效角色走 4xx；具体码由角色面既有契约决定，此处不锁死
    expect(
        roleBind.status(),
        `应为 4xx，实际 ${roleBind.status()}：${text}`,
    ).toBeGreaterThanOrEqual(400);
    expect(roleBind.status()).toBeLessThan(500);
});

// (a) demote — task-2166：J8 的 BL-354 场景仍是不可判定占位（无断言、无证据）。
// 原 skip 不产生覆盖读数，保留它只增加 host 的 skip 噪声；BL-354 关闭后按 SPEC 5 重立。

// 0680-J9（档位徽标双语）：旧本用例点击 `agent-skills-toggle-*` / `agent-skills-list` 并读
// `agent-skill-scope-*`，而当前产品面已迁到 `InstanceAgentSkillsDialog`（`instance-agent-skill-scope-*`）；
// 同一断言现由 mock E2E `task402-instance-agent-skills.spec.ts`（zh「工作区级/实例级」+ scopeType）
// 与组件单测 `InstanceAgentSkillsDialog.spec.ts`（zh/en 双语）承接。real 层保留其余 J1/J2/J3 真栈链。
