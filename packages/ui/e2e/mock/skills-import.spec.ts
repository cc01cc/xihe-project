import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { fulfilJson } from "./helpers/route-stubs";

/**
 * 实例层「导入技能」写面（mock 车道）。
 *
 * <p>只验**一条真链路**：持有 `MANAGE_SKILL_LIBRARY` → 入口可点 → 填 JSON 批 → 提交 → 夹具返回
 * `SkillImportResponse`（`created:1`）→ 列表从 1 行变 2 行。之所以要 e2e 而不只单测：单测里
 * `submit` 是注入的假函数，这条路证明不了「面板真的把 `api.importSkillDefinitions` 接到了
 * `POST /api/v1/skills/import`，且成功后真的重取列表」。</p>
 *
 * <p>第二条用例验**无权时的入口形态**：置灰 + 理由在，对话框打不开。这是 Lead 的硬口径
 * 「不得隐藏」（隐藏 = 让人以为产品没有导入能力）。</p>
 *
 * <p>夹具口径：`GET /skills` 回 `{ items }`（`SkillListResponse`，列表不带 body）；
 * `POST /skills/import` 回 `{ results, rejected, summary }`。形状照 `docs/api/openapi.yaml`
 * 的 `SkillImportResponse`，不额外塞 UI 自己需要但契约没有的字段。</p>
 */

/** 64 位 hex：openapi 用 `^[0-9a-f]{64}$` 校验，夹具不许糊弄成短串（同 preview/mock/data/skills.ts）。 */
const HASH = "a3f1c9d2b47e8065b0c4e7f2139d5a86".repeat(2);

function skillRow(overrides: Record<string, unknown> = {}) {
    return {
        skillId: "skill-0001-instance-commit-msg",
        name: "commit-msg-review",
        definitionScope: { type: "instance", workspaceId: null },
        description: "按仓库提交规范检查 commit message。",
        bodyTokensEst: 412,
        oversize: false,
        trusted: false,
        sourcePath: "skills/commit-msg-review/SKILL.md",
        contentHash: HASH,
        version: 3,
        attachments: [],
        createdAt: "2026-11-01T09:00:00Z",
        updatedAt: "2026-11-12T07:41:00Z",
        ...overrides,
    };
}

function permissionsBody(includeSkillLibrary: boolean) {
    return {
        userId: "mock-user",
        instanceCapabilities: ["config:instance:admin"],
        instancePermissions: [
            { actionClass: "MANAGE_ROLES", resource: "*" },
            { actionClass: "MANAGE_INSTANCE_CONFIG", resource: "*" },
            ...(includeSkillLibrary
                ? [{ actionClass: "MANAGE_SKILL_LIBRARY", resource: "*" }]
                : []),
        ],
    };
}

const IMPORT_BODY = JSON.stringify(
    {
        definitionScope: { type: "instance" },
        skills: [
            {
                name: "release-notes-check",
                description: "按发布清单核对版本号、CHANGELOG 与截图证据",
                body: "## 步骤\n\n1. 读 CHANGELOG 的最新一节\n2. 核对 package.json 版本",
                sourcePath: "skills/release-notes-check/SKILL.md",
            },
        ],
    },
    null,
    2,
);

test.describe("实例层技能导入（task-167）", () => {
    // 第二条用例故意让 `/me/permissions` 少一个原子——这不是错误响应，不触达 allow 清单。
    test.use({ mockAllow: [...DEFAULT_MOCK_ALLOW] });

    test("有写权限：点导入 → 填批 → POST 200 → 列表多一行", async ({ page }) => {
        const items = [skillRow()];

        await setupMockAuth(page);
        await page.route("**/api/v1/me/permissions", (route) =>
            fulfilJson(route, permissionsBody(true)),
        );
        // 面板对**三个作用域**各发一条列表请求（`agentSkill.ts:295-315`：`/skills` = 实例、
        // `?definitionScope=workspace&workspaceId=…`、`?definitionScope=user`）。
        // 原正则 `/\/api\/v1\/skills$/` 锚在完整 URL 末尾，带 query 的请求永远不匹配 ⇒
        // workspace/user 两条落到 404 兜底，`page-failures` 三通道门把用例判红（正文断言全过）。
        // 判据：实例层 1 行；另两层回**合法空集**（不伪造行，空态照旧可见）。
        await page.route(/\/api\/v1\/skills(\?|$)/, (route) => {
            const scope = new URL(route.request().url()).searchParams.get("definitionScope");
            return fulfilJson(route, {
                items: scope === null || scope === "instance" ? items : [],
            });
        });
        await page.route("**/api/v1/skills/import", (route) => {
            expect(route.request().method()).toBe("POST");
            const body = route.request().postDataJSON() as {
                definitionScope: { type: string };
                skills: Array<Record<string, unknown>>;
            };
            // 契约同形：作用域是实例、批里每条含 name/description/body/sourcePath。
            expect(body.definitionScope.type).toBe("instance");
            const created = body.skills[0];
            items.push(
                skillRow({
                    skillId: "skill-9001-release-notes-check",
                    name: created.name,
                    description: created.description,
                    sourcePath: created.sourcePath,
                    version: 1,
                }),
            );
            return fulfilJson(route, {
                results: [
                    {
                        skillId: "skill-9001-release-notes-check",
                        name: created.name,
                        action: "created",
                        version: 1,
                        bodyTokensEst: 18,
                        oversize: false,
                    },
                ],
                rejected: [],
                summary: { created: 1, updated: 0, unchanged: 0, rejected: 0, oversize: 0 },
            });
        });

        // 技能页在资源模块，全平台层是 `?layer=INSTANCE`（默认层是本工作区）。
        await page.goto("/resources/skills?layer=INSTANCE");

        const entry = page.getByTestId("skills-import");
        await expect(entry).toBeVisible();
        await expect(entry).toBeEnabled();
        await expect(page.locator('[data-testid^="skill-item-"]')).toHaveCount(1);

        await entry.click();
        await expect(page.getByTestId("skills-import-dialog")).toBeVisible();
        await page.getByTestId("skills-import-json").fill(IMPORT_BODY);
        await page.getByTestId("skills-import-submit").click();

        // 提交成功后：对话框给"这批发生了什么"（新建 1），面板重取列表 ⇒ 2 行。
        // `skills-import-result` 这个 testid 在同一时刻命中两个元素：对话框里的成功 Alert
        // （`SkillsImportDialog.vue:218`）与面板底部的「最近一次导入」摘要
        // （`SkillsResourceView.vue:524`）—— 产品有意两处都留结果。裸 `getByTestId` 会撞
        // strict mode（改前基线红在这里），所以按区域收敛到对话框内。
        const importDialog = page.getByTestId("skills-import-dialog");
        await expect(importDialog.getByTestId("skills-import-result")).toBeVisible();
        await expect(importDialog.getByTestId("skills-import-result-summary")).toContainText(
            "新建 1",
        );
        await expect(page.locator('[data-testid^="skill-item-"]')).toHaveCount(2);
        await expect(page.getByTestId("skill-item-skill-9001-release-notes-check")).toBeVisible();
    });

    test("无写权限：入口仍在但置灰 + 理由说人话（不点名原子常量），对话框打不开", async ({
        page,
    }) => {
        await setupMockAuth(page);
        await page.route("**/api/v1/me/permissions", (route) =>
            fulfilJson(route, permissionsBody(false)),
        );
        // 同上：列表请求带 query 时原 `$` 锚正则不匹配 ⇒ workspace/user 两条 404。
        // 实例层给 1 行、其它作用域合法空集。
        await page.route(/\/api\/v1\/skills(\?|$)/, (route) => {
            const scope = new URL(route.request().url()).searchParams.get("definitionScope");
            return fulfilJson(route, {
                items: scope === null || scope === "instance" ? [skillRow()] : [],
            });
        });

        // 技能页在资源模块，全平台层是 `?layer=INSTANCE`（默认层是本工作区）。
        await page.goto("/resources/skills?layer=INSTANCE");

        const entry = page.getByTestId("skills-import");
        // 隐藏 = 让人以为产品没有导入能力 ⇒ 入口必须还在。
        await expect(entry).toBeVisible();
        await expect(entry).toBeDisabled();
        const reason = page.getByTestId("skills-write-disabled");
        await expect(reason).toBeVisible();
        // 这条钉的是**原子常量** `MANAGE_SKILL_LIBRARY` 与用户可见文案两面：文案去泄露后
        // 只钉常量会恒红 —— 改文案没改断言，且只跑了改过的 spec，所以红了两笔才被发现。
        // 两面都要有，只留一面就是当初的原始形态：
        //   正向 —— 钉用户真正看到的人话；
        //   反向 —— 钉住常量不许回流进用户文案（这条面另有仪器：DEV-011 §14 的「权限原子/枚举常量」
        //   形态 /[A-Z][A-Z0-9]+(_[A-Z0-9]+)+/ 由 check:copy-leak 在技能三面上跑，当前 0 命中）。
        await expect(reason).toContainText("管理实例技能库");
        await expect(reason).not.toContainText("MANAGE_SKILL_LIBRARY");

        // 置灰按钮点不出对话框（Playwright 的 click 会因 disabled 超时，所以用 force 验一下没有副作用）。
        await entry.click({ force: true });
        await expect(page.getByTestId("skills-import-dialog")).toHaveCount(0);
    });
});
