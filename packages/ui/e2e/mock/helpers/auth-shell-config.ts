/**
 * 页面壳桩①：身份/权限投影、配置域与 provenance、组织树、preset 词表、主体空集。 注册位置保持在兜底路由之后（LIFO 语义见 auth.ts 头注释）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import {
    API_INPUT_TYPES_FIXTURE,
    ORG_UNIT_NODES_FIXTURE,
    PROVIDER_CATALOG_FIXTURE,
    ROLE_CATALOG_FIXTURE,
    agentTemplatesResponse,
    buildConfigMetaKeys,
    parseConfigMetaPath,
} from "./stub-families";
import { type Page } from "@playwright/test";
import { MOCK_WORKSPACE_ID, INSTANCE_CONFIG_FIXTURES } from "./auth-fixtures";

export interface ShellConfigContext {
    permissionAtoms: readonly { actionClass: string; resource: string }[];
    workspaceRole: string;
    workspaceAdmin: boolean;
    resolvedCapabilities: Record<string, unknown>;
}

export async function installShellConfigStubs(page: Page, ctx: ShellConfigContext): Promise<void> {
    const { permissionAtoms, workspaceRole, workspaceAdmin, resolvedCapabilities } = ctx;
    // ─────────────────────────────────────────────────────────────────────────────
    // 页面壳一挂载就会发起、此前**完全没有夹具**的 23 个 (method, path)。
    // 它们是**固定开销**不是被测行为（身份投影 / 配置域 / 后台流 / 工作区面板 / MCP 工具网关）。
    // 缺它们的症状在兜底改 404 之后是「整条用例红在 mock-test.ts:70 的『无意外浏览器侧
    // 失败』上」—— 实测 22 条新红里 21 条的**正文断言全过**：红来自严格门，不是产品故障。
    // 纪律：只处理对应 method（其余 route.fallback()）；每族写形状来源；**禁止 `{}`**、
    // 禁止「数组或包装对象都收」。注册位置在兜底之后 ⇒ LIFO 优先。
    // ─────────────────────────────────────────────────────────────────────────────

    // ① 身份与权限投影。来源：preview mock 的 `/auth/me`（api-server.ts:314）与
    //    `/me/permissions`（:352）；id/name/email 与本文件 localStorage 种子一致。
    await page.route("**/api/v1/auth/me", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                id: "user-1",
                name: "Test User",
                email: "test@xihe.local",
                // **`workspaceAdminOf` 必须存在**。真实 CP 的 `CapabilitiesView` 恒带这一位
                // （工件佐证：`src/views/settings/__tests__/ToolFacesView.spec.ts:92-94` 记着「只写
                // `ownerId` 而不写 `workspaceAdminOf`，那是现实中不存在的属主」）。缺了它，`auth.ts:237`
                // 的 `capabilities.value.workspaceAdminOf.includes(id)` 会在**非实例管理员**路径上抛
                // `Cannot read properties of undefined (reading 'includes')`。
                capabilities: resolvedCapabilities,
            }),
        });
    });

    await page.route("**/api/v1/me/permissions", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: Object.entries(resolvedCapabilities)
                    .filter(([, granted]) => granted === true)
                    .map(([name]) => name),
                instancePermissions: permissionAtoms,
                workspaces: [
                    {
                        workspaceId: MOCK_WORKSPACE_ID,
                        workspaceRole,
                        workspaceAdmin,
                        permissions: permissionAtoms,
                    },
                ],
            }),
        });
    });

    // ② 配置域：`GET /api/v1/config/{domain}` → CP 的 config string map。
    //    带 `?layer=` 时 CP 回 `{ domain, layer, entries, envOverridden }`，不带则**直接回 map**
    //    （preview api-server.ts 的两个分支）。未知域不接 —— 继续走兜底 404 保持「没桩」可见。
    await page.route("**/api/v1/config/*", async (route) => {
        const request = route.request();
        if (request.method() !== "GET") return route.fallback();
        const url = new URL(request.url());
        const domain = url.pathname.split("/").pop() ?? "";
        const fixture = INSTANCE_CONFIG_FIXTURES[domain];
        if (!fixture) return route.fallback();
        // wire 是 string map：非字符串值序列化成 JSON 字符串（同 preview entriesFor）。
        const entries: Record<string, string> = {};
        for (const [key, value] of Object.entries(fixture)) {
            entries[key] = typeof value === "string" ? value : JSON.stringify(value);
        }
        const layer = url.searchParams.get("layer");
        const body = layer
            ? {
                  domain,
                  layer,
                  entries,
                  envOverridden: {},
                  ...(url.searchParams.get("includeMeta") === "true" ? { keys: [] } : {}),
              }
            : entries;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(body),
        });
    });

    // ②b 配置域 provenance：`GET /api/v1/config/{domain}/meta?layer=` → `{ keys: ConfigKeyMeta[] }`。
    //     这条**必须单独注册**：上面那条 `**/api/v1/config/*` 的 `*` 不跨 `/` ⇒ 只匹配
    //     `config/{domain}`，带 `/meta` 的请求此前一律 404（实测 12 域 × 13 次 warn，最高频族）。
    //     域 → 键集合来自同一份实例夹具，**不另起一份清单**（两份清单必然漂移）。
    //     形状与 preview api-server.ts:1484-1539 一致；生成逻辑见 helpers/stub-families.ts。
    await page.route("**/api/v1/config/*/meta*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const domain = parseConfigMetaPath(url.pathname);
        if (!domain) return route.fallback();
        const fixture = INSTANCE_CONFIG_FIXTURES[domain];
        if (!fixture) return route.fallback();
        const entries: Record<string, string> = {};
        for (const [key, value] of Object.entries(fixture)) {
            entries[key] = typeof value === "string" ? value : JSON.stringify(value);
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ keys: buildConfigMetaKeys(entries) }),
        });
    });

    // Workspace-scoped config is a separate path from the instance/user config
    // routes above. The neutral fixture mirrors the same domain entries for both the layer
    // view and its provenance request; otherwise every workspace settings mount leaves two
    // 404s per configured domain in the strict browser-failure gate.
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/config\/(agent-config|approval-policy|job-policy)(\/meta)?(?:\?.*)?$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            const url = new URL(route.request().url());
            const match = /\/config\/([^/]+)(\/meta)?$/.exec(url.pathname);
            const domain = match?.[1] ?? "";
            const fixture = INSTANCE_CONFIG_FIXTURES[domain];
            if (!fixture) return route.fallback();
            const entries: Record<string, string> = {};
            for (const [key, value] of Object.entries(fixture)) {
                entries[key] = typeof value === "string" ? value : JSON.stringify(value);
            }
            if (match?.[2] === "/meta") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({
                        keys: buildConfigMetaKeys(entries).map((key) =>
                            Object.assign(key, { source: "workspace" }),
                        ),
                    }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(
                    url.searchParams.get("includeMeta") === "true"
                        ? { domain, layer: "workspace", entries, envOverridden: {} }
                        : entries,
                ),
            });
        },
    );

    // The MCP budget panel is mounted from both workspace settings and the
    // instance resources page. An empty cap list is a legal neutral state.
    await page.route(/\/api\/v1\/instance\/mcp\/budget-caps(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });

    // The managed-Node panel reads the effective download proxy on mount.
    // A direct/no-credential view is the neutral state and never invents a host.
    await page.route(/\/api\/v1\/instance\/mcp\/runtimes\/node\/proxy(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                source: "direct",
                selection: "direct",
                proxyKey: null,
                protocol: null,
                host: null,
                port: null,
                credentialId: null,
                noProxy: [],
                legacyConfig: null,
                environment: null,
                direct: true,
                instanceDefaultSelection: "direct",
                approvedProxyKeys: [],
                allowDirect: true,
                revision: 0,
                configError: null,
            }),
        });
    });

    // ②c 其余读面族：形状全部照产品侧消费点/预览 mock 的真实实现，
    //     不是「最小桩」—— 每个端点的语义约束写在 helpers/stub-families.ts 的夹具注释里。
    await page.route("**/api/v1/provider-catalog", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(PROVIDER_CATALOG_FIXTURE),
        });
    });

    await page.route("**/api/v1/api-input-types", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(API_INPUT_TYPES_FIXTURE),
        });
    });

    // 组织单元树：信封 `{ nodes }`（裸数组会被 api.ts 的信封校验抛）。
    // `q` 名字搜、`parentId` 懒加载子级 —— 两者都按夹具过滤，不忽略参数
    // （忽略 `parentId` 会让展开任意节点都返回根节点，树看起来「有内容」但是错的）。
    await page.route(/\/api\/v1\/org-units(\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const parentId = url.searchParams.get("parentId");
        const q = url.searchParams.get("q");
        const nodes = q
            ? ORG_UNIT_NODES_FIXTURE.filter((node) => node.name.includes(q))
            : parentId
              ? ORG_UNIT_NODES_FIXTURE.filter((node) => node.parentId === parentId)
              : ORG_UNIT_NODES_FIXTURE.filter((node) => node.parentId === null);
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ nodes }),
        });
    });

    // The merged members table reads instance role bindings as soon as a unit loads.
    // An empty set is the honest fixture here: no explicit role bindings in mock data.
    await page.route("**/api/v1/bindings*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const scope = url.searchParams.get("scope") === "workspace" ? "workspace" : "instance";
        const scopeId = scope === "workspace" ? (url.searchParams.get("scopeId") ?? null) : null;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ scopeType: scope, scopeId, bindings: [] }),
        });
    });
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/agents\/[^/]+\/effective-cap(?:\?.*)?$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            const pathname = new URL(route.request().url()).pathname;
            const parts = pathname.split("/");
            const workspaceId = parts[4] ?? "";
            const principalId = parts[6] ?? "";
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    principalId,
                    workspaceId,
                    effectiveCap: [],
                    capSource: { binding: "role-binding" },
                    provenance: {
                        principalGrantIds: [],
                        bindingGrantIds: [],
                        grantSources: {},
                    },
                    defaultGrants: { readFace: [] },
                    bound: false,
                }),
            });
        },
    );
    await page.route(
        /\/api\/v1\/agent-principals\/[^/]+\/persona\/revisions(?:\?.*)?$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: "[]",
            });
        },
    );

    await page.route("**/api/v1/agent-templates*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(
                agentTemplatesResponse(
                    url.searchParams.get("layer"),
                    url.searchParams.get("workspaceId"),
                ),
            ),
        });
    });
    // `api.getAgentTemplates()` uses the merged config-domain alias rather than the
    // dedicated `/agent-templates` path. An empty template set is the valid default.
    await page.route("**/api/v1/agent-config*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const layer = url.searchParams.get("layer");
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                layer: layer === "workspace" || layer === "instance" ? layer : "user",
                workspaceId:
                    layer === "workspace" ? (url.searchParams.get("workspaceId") ?? null) : null,
                templates: [],
            }),
        });
    });

    // `GET /api/v1/presets/catalog?locale=` **补桩**：该路由真实存在（`docs/api/openapi.yaml:5438-5454`，
    // operationId `getRoleCatalog`），页面请求它是对的，
    // 缺桩的 404 是**夹具缺口**；把 404 放进 spec 的 `mockAllow` 等于把错误行为固化成契约。
    // 词表「不私抄」的判据成立 ⇒ 夹具只列本 helper 身份投影里真的会判的原子（子集不是全集），
    // 来源与边界写在 `helpers/stub-families.ts` 的 `ROLE_CATALOG_FIXTURE` 头注释里。
    await page.route("**/api/v1/presets/catalog*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(ROLE_CATALOG_FIXTURE),
        });
    });
}
