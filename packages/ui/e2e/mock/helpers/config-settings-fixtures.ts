/**
 * Config Settings 三层的域折叠与自助权限桩。
 *
 * <p>由 `config-settings.spec.ts` 拆分而来。
 */
import { DEFAULT_MOCK_ALLOW, test } from "./mock-test";
import { type Page, type Route } from "@playwright/test";
import { PERMISSION_ATOMS } from "./auth";
/**
 * 断言前置：确保域卡处于**展开**态 —— 只在「字段还不在 DOM 里」时点标题按钮。
 *
 * 为什么不能「点一次标题按钮就当作展开」：`ConfigDomainPanel` 的 `expanded` 默认 **true**，
 * 那一次点击于是反过来变成**收起**，断言前 `config-field-<domain>-*` 一个都取不到
 * （实测：失败时卡片是 `▸` +「N 项 展开查看全部设置」）。
 *
 * 判据用「字段是否已在 DOM 里」，不依赖 `aria-expanded` —— 展开与否的**结果**才是断言要用的东西。
 * 与单测侧的 `ensureDomainExpanded` 同一判据，这里是 e2e 侧的同形修法。
 * 断言本身一行未放宽。
 */
export async function ensureDomainExpanded(page: Page, domain: string): Promise<void> {
    if ((await page.locator(`[data-testid^="config-field-${domain}-"]`).count()) > 0) return;
    await page.getByTestId(`config-domain-toggle-${domain}`).click();
}

/**
 * 本 spec 的桩是「catch-all（`**` 前缀 + `/api/v1/**`）→ `{}`」起手，于是 `GET /me/permissions`
 * 拿到**空投影**。实例层域页的读面判据是动作原子 `READ_INSTANCE_CONTENT`（不是能力位 `isInstanceAdmin`）——
 * 判据见 `src/views/settings/SettingsDomainView.vue:86-92`：
 * `selfPermissionsStatus==="ready" && !auth.canReadInstanceContent` ⇒ 渲染 403 视图、**不挂域面板**。
 * 本 spec 的 beforeEach 已种能力位（:51-78 的 `localStorage["xihe-user"].capabilities`），缺的正是这份原子投影
 * ⇒ 八条用例红在 `settings-domain-title` / `config-domain-*` 上（element not found）。
 *
 * <p>修法与同族先例一致（`screenshots.spec.ts` 等既有 spec）：
 * **只补这一条投影**，原子表复用夹具导出 `PERMISSION_ATOMS`（已含 `READ_INSTANCE_CONTENT`），
 * 不在这里手写第二份词表。**必须注册在兜底之后**（Playwright LIFO ⇒ 后注册优先），
 * 否则被 `{}` 兜底吃掉。</p>
 */
export async function mockSelfPermissions(page: Page): Promise<void> {
    await page.route("**/api/v1/me/permissions", (route: Route) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "u1",
                instanceCapabilities: ["isInstanceAdmin", "isInstanceSuper", "canCreateWorkspace"],
                // 写面原子已收口进夹具词表（`helpers/auth.ts` 的 `PERMISSION_ATOMS`，判据：
                // 实例层写面 = `WRITE_INSTANCE_CONTENT`，不看能力位 `isInstanceAdmin`）。
                // **本文件不再自己拼原子**，只引用夹具词表。
                instancePermissions: PERMISSION_ATOMS,
                workspaces: [
                    {
                        workspaceId: "11111111-1111-4111-8111-111111111111",
                        workspaceRole: "WS_OWNER",
                        workspaceAdmin: true,
                        permissions: PERMISSION_ATOMS,
                    },
                ],
            }),
        });
    });
}

// `shows an error banner when layer config cannot be loaded` 用
// `route.abort("connectionrefused")` **故意**制造网络失败（验"保存失败"横幅），逐条放行该信号。
test.use({ mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`net::ERR_CONNECTION_REFUSED`] });

export const CONFIG_DOMAINS: Record<string, Record<string, string>> = {
    "model-config": {
        profile: JSON.stringify({
            providerId: "deepseek",
            connectionKey: "default",
            model: "deepseek-chat",
        }),
        temperature: "0.7",
        defaults: '{"softThresholdPct":0.8}',
        templates: "[]",
    },
    embedding: { model: "text-embedding-3-small", dimensions: "1536" },
    rag: { chunkSize: "1000", topK: "5" },
    "agent-config": { useRegistry: "true", presets: "[]", templates: "[]" },
    "agent-profile": { userName: "zero" },
    "user-preference": { theme: "dark" },
    logging: { logLevel: "INFO", levelCp: "DEBUG" },
    "approval-policy": { mode: "manual" },
};
