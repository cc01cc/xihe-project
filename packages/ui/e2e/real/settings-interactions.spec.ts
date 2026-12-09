import { generateE2EPassword } from "./helpers/password";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { test, expect } from "@playwright/test";
import type { APIRequestContext, Page } from "@playwright/test";

const SHARED_PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

async function registerAndLogin(page: Page, request: APIRequestContext, name: string) {
    const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email: `${name}-${Date.now()}@test.com`, password: SHARED_PASSWORD, name },
    });
    const auth = await reg.json();
    await page.addInitScript(
        ({ token, user, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify({ ...user, workspaceId }));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: workspaceId, name: "Default Workspace" }),
            );
        },
        { token: auth.accessToken, user: auth.user, workspaceId: auth.workspaceId },
    );
    return auth;
}

test.describe("@host Settings — Tier Tabs & Interactions", () => {
    test("saving a config value triggers success toast that does not cover the save button", async ({
        page,
        request,
    }) => {
        await registerAndLogin(page, request, "save-toast");
        // task-1435：model-config 域刻意不重复渲染 `settings-domain-title`（页头与左栏已承担），
        // 因此以域页根节点与模型提供方分区作为现行加载锚点。
        await page.goto("/settings/user/model-config", { waitUntil: "load" });
        await expect(page.getByTestId("settings-domain-view")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("provider-hub")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        const profilePanel = page.getByTestId("config-domain-model-config");
        await expect(profilePanel).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // task-225 / ConfigDomainPanel.vue:103：域卡默认展开，toggle 是「收起」而不是「展开」。
        // 先钉默认展开态，再直接操作字段；不得用强制点击把已展开的面板收起来。
        await expect(profilePanel.getByTestId("config-domain-toggle-model-config")).toHaveAttribute(
            "aria-expanded",
            "true",
        );

        // context-policy 首字段是数字输入（ConfigDomainPanel.vue:940/977 的 config-text/config-number）；
        // 只取面板内第一个 input，语义仍是「改一个值 → 保存」。
        // task-285：model-config 的 typed 叶子字段；选择声明的 softThresholdPct（0–1）。
        // 固定成一个与默认 0.72 不同、仍在 step 内的值；旧用例填 6 位时间戳，越过 max 后会弹失败 toast。
        const editInput = profilePanel
            .getByTestId("config-field-model-config-defaults.softThresholdPct")
            .locator("input");
        await expect(editInput).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await editInput.fill("0.31");

        const saveBtn = profilePanel.getByRole("button", { name: "保存", exact: true });
        await expect(saveBtn).toBeVisible();
        await saveBtn.click();

        // 该面板同样会对失败弹 toast；只接受成功文案，避免把“保存失败”误读成保存成功。
        const toast = page
            .locator("[data-sonner-toast]")
            .filter({ hasText: /已保存|Saved/ })
            .first();
        await expect(toast).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        const saveBox = await saveBtn.boundingBox(),
            toastBox = await toast.boundingBox();
        if (saveBox && toastBox) {
            const overlap = !(
                toastBox.x + toastBox.width < saveBox.x ||
                toastBox.x > saveBox.x + saveBox.width ||
                toastBox.y + toastBox.height < saveBox.y ||
                toastBox.y > saveBox.y + saveBox.height
            );
            expect(overlap).toBe(false);
        }
        // Evidence screenshot (dynamic content — no pixel baseline).
        await page.screenshot({
            scale: "css",
            path: test.info().outputPath("settings-save-toast.png"),
            fullPage: true,
        });
    });
});
