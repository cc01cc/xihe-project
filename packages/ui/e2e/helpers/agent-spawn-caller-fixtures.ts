/**
 * agent-spawn-caller 的隔离库查询/夹具与 CP 权限辅助。
 *
 * <p>由 `agent-spawn-caller.spec.ts` 拆分而来。
 */
import { expect, type APIRequestContext, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { CP_URL } from "../real/helpers/journey";
import { seedUserGrantPermissions } from "../real/helpers/user-grants";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import {
    queryIsolatedPostgres,
    requireUuid as requireUuidShared,
    scalarCount,
} from "./isolated-postgres";

export { UUID_PATTERN, queryIsolatedPostgres, scalarCount } from "./isolated-postgres";
export const fakeLlmUrl = new URL(CP_URL);
fakeLlmUrl.port = process.env.XIHE_FAKE_LLM_PORT ?? "13642";
export const FAKE_LLM_URL = fakeLlmUrl.origin;

export function requireUuid(value: string): string {
    return requireUuidShared(value, "Expected a UUID from the isolated host stack");
}

/**
 * 建会话前给本 spec 的 owner 补一条 READY 的 fake-LLM USER 连接。
 *
 * `SessionProviderDefaults.resolve` 走「agent 默认模型 → 生效 llm-provider profile → 400
 * PROVIDER_REQUIRED」。真栈上实例层 profile 是 `openai/default/fake-openai`，而
 * `ConfigService.strictResolveConnection` 对 **instance 层 profile 解析到"消费方自己的 USER
 * 连接"**；runner 只为 admin 账号建了那条连接，spec 自注册的用户看不见 ⇒ 建会话 409
 * `LLM_PROFILE_CONFLICT`（spawn12d 实测）。这里按同一 providerId/connectionKey/model 给 owner
 * 建一条（写法同 `config-run-effective.spec.ts`，已存在则复用）。
 */
export async function ensureFakeChatConnection(
    request: APIRequestContext,
    headers: Record<string, string>,
): Promise<void> {
    const existing = await request.get(`${CP_URL}/api/v1/provider-connections`, { headers });
    expect(existing.ok(), await existing.text()).toBeTruthy();
    const listed = (await existing.json()) as {
        connections?: Array<{ id: string; providerId?: string; status?: string }>;
    };
    const ready = (listed.connections ?? []).find(
        (item) => item.providerId === "openai" && item.status === "READY",
    );
    if (ready) return;
    const created = await request.post(`${CP_URL}/api/v1/provider-connections`, {
        headers,
        data: {
            providerId: "openai",
            apiTypeId: "openai-chat-completions",
            apiTypeVersion: 1,
            apiKey: "sk-fake-openai-key",
            connectionKey: "default",
            label: "E2E spawn fake LLM",
            scope: "USER",
            modelDiscovery: "manual",
            manualModels: ["fake-openai"],
            baseUrl: `${FAKE_LLM_URL}/openai/v1`,
        },
    });
    expect(created.status(), await created.text()).toBe(201);
    const connection = (await created.json()) as { id: string };
    const verified = await request.post(
        `${CP_URL}/api/v1/provider-connections/${connection.id}/verify`,
        { headers },
    );
    expect(verified.ok(), await verified.text()).toBeTruthy();
}

/**
 * 单次发送，不套 `sendChat` 的"用户气泡可见"成功判据。
 *
 * `sendChat` 的健壮性循环以「乐观用户气泡出现」为成功标志：本 spec 发送后 UI 立刻弹出常驻审批模态
 * （覆盖层挡住气泡判定），循环会反复重试点击、被模态拦截，直到 240s 超时——而模态里已经是本次请求
 * 的参数（spawn12e 实测：发送其实成功）。真正的判据在调用方：审批模态必须在 60s 内出现且能批准，
 * 这一条比"气泡可见"更强，因此这里只做一次可靠点击。
 */
export async function sendSpawnMessage(page: Page, text: string): Promise<void> {
    const input = page.getByTestId("chat-input"),
        send = page.getByTestId("chat-send-button");
    // 不用固定 sleep（packages/ui/AGENTS.md 禁 waitForTimeout）：每次 fill 后轮询「发送按钮已可用」
    // 作为"fill 已落到 store"的就绪信号；未就绪才重填，最多 6 次，仍不就绪交给下面的显式 timeout 报错。
    for (let attempt = 0; attempt < 6; attempt++) {
        await input.click().catch(() => {});
        await input.fill(text);
        const ready = await expect
            .poll(() => send.isEnabled().catch(() => false), {
                timeout: ACTION_TIMEOUT_MS,
                intervals: [200, 400, 800],
            })
            .toBe(true)
            .then(() => true)
            .catch(() => false);
        if (ready) break;
    }
    await expect(send).toBeEnabled({ timeout: LONG_TIMEOUT_MS });
    await send.click();
}

export function seedUserSpawnPermissions(userId: string, workspaceId: string): void {
    seedUserGrantPermissions(userId, [
        { actionClass: "CREATE_ACCOUNT", resource: "*" },
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceId },
        { actionClass: "SPAWN_AGENT", resource: "*" },
    ]);
}

// 定性（源码核对 + 真栈实证）：
// **给 agent 增加能力的合法入口是 instance 面角色绑定**，不是 workspace 角色绑定。
//   - `AgentBindingAtomPolicy.assertWithinCap` / `AgentPrincipalRoleBindingService.requireWithinCap`
//     对 instance 绑定（workspaceId == null）直接放行（"pass by construction"）；
//   - `AgentPrincipalService.validateGrantableRoles` 只查「角色存在 / 非 agent 禁授原子 /
//     调用者在实例面可授」，**不含 cap 门**，所以创建时带 roleIds 就能把能力物化到主体；
//   - workspace 角色绑定只表达可达性（role=reach），扩能力必 409 ROLE_BINDING_EXCEEDS_CAP。
// 因此 fixture 建一条只含 SPAWN_AGENT 的角色，创建主体时用 roleIds 绑到 instance 面，再设 workspace cap。
export function createSpawnCapabilityRole(): string {
    const suffix = randomUUID().replaceAll("-", "").slice(0, 8).toUpperCase();
    // 用 CTE + 顶层 SELECT 取回 id：`psql -c "INSERT … RETURNING id"` 除结果行外还会打印
    // 命令标签 `INSERT 0 1`，`requireUuid` 会因此拿到两行而失败（spawn12 实测）。顶层是
    // SELECT 时标签不再输出，`ON CONFLICT DO UPDATE` 走到更新分支也能拿回同一 id。
    const presetId = requireUuid(
        queryIsolatedPostgres(`
    WITH upserted AS (
      INSERT INTO grant_presets (id, name, display_name, description, is_system)
      VALUES (gen_random_uuid(), 'E2E_SPAWN_${suffix}', 'E2E spawn ${suffix}',
              'E2E fixture: single SPAWN_AGENT atom (BL-314)', FALSE)
      ON CONFLICT (name) DO UPDATE SET updated_at = NOW()
      RETURNING id)
    SELECT id FROM upserted
  `),
    );
    queryIsolatedPostgres(`
    INSERT INTO grant_preset_atoms (role_id, action_class, resource_pattern)
    VALUES ('${presetId}'::uuid, 'SPAWN_AGENT', '*')
    ON CONFLICT DO NOTHING
  `);
    return presetId;
}

/**
 * setWorkspaceCap/重算之后：SPAWN_AGENT 必须仍以"单原子 + source=preset + preset_binding 背书"存在。
 *
 * 资源维度注意：`PresetGrantMaterializer` 对 `resource_pattern = '*'` 会**省略** `resource` 键，canonical
 * 形态是 `{"actionClass":"action:SPAWN_AGENT"}`（原子带 `action:` 前缀）。所以这里不能要求
 * `resource:"*"` —— spawn12 实测该行确实存在，却因多要求一个键而被判 0 行。
 */
export function assertSpawnGrantSurvivedCapPut(principalId: string, presetId: string): void {
    const rows = scalarCount(`
    SELECT count(*) FROM grants g
    WHERE g.subject_type = 'agent_principal' AND g.subject_id = '${principalId}'::uuid
      AND g.source = 'assigned'
      AND g.permissions @> '[{"actionClass":"action:SPAWN_AGENT"}]'::jsonb
      AND jsonb_array_length(g.permissions) = 1
      AND EXISTS (
        SELECT 1 FROM grant_preset_bindings b
        WHERE b.subject_type = 'agent_principal' AND b.subject_id = g.subject_id
          AND b.role_id = '${presetId}'::uuid)
  `);
    if (rows !== 1) {
        throw new Error(
            "SPAWN_AGENT grant did not survive setWorkspaceCap as a bound single-atom role row",
        );
    }
}
