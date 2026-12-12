/**
 * e2e 公共 Page Object 集合（三个类合一个模块，零覆盖损失的目录压缩）。
 *
 * - `BaseModalPage`：modal 背板 / overlay / content 定位与开合判定。
 * - `ChatPage`：composer 输入、发送、附件、MessageScroller 交互；`goto()` 的默认
 *   workspaceId 必须是 UUID —— 路由用 `isUuid` 守卫，非 UUID 会被判「链接无效」并回列表页。
 *   这里刻意写字面量而不 import mock 夹具：本类同时被 `e2e/real/**` 使用，反向依赖
 *   `e2e/mock/helpers` 会把真实链路绑到 mock 车道的种子上。
 * - `I18nPage`：`xihe-language` 的读写（唯一持久化键）。
 */
import { expect } from "@playwright/test";
import type { Page, Locator } from "@playwright/test";

/** setInputFiles 只接受同质数组，调用方一律传 payload。 */
export type FilePayload = { name: string; mimeType: string; buffer: Buffer };

export class BaseModalPage {
    readonly page: Page;
    readonly backdrop: Locator;
    readonly overlay: Locator;
    readonly content: Locator;

    constructor(page: Page) {
        this.page = page;
        this.backdrop = page.locator('[data-testid="modal-backdrop"]');
        this.overlay = page.locator('[data-testid="modal-overlay"]');
        this.content = page.locator('[data-testid="modal-content"]');
    }

    async openWithInjectedHTML(html: string): Promise<void> {
        await this.page.evaluate((injectedHtml) => {
            const div = document.createElement("div");
            div.innerHTML = injectedHtml;
            document.body.appendChild(div);
        }, html);
    }

    async clickBackdrop(): Promise<void> {
        // Click at the top-left corner of the overlay to avoid the centered modal content
        await this.overlay.click({ position: { x: 0, y: 0 } });
    }

    async isOpen(): Promise<boolean> {
        return await this.backdrop.isVisible().catch(() => false);
    }
}

export class ChatPage {
    readonly page: Page;
    readonly input: Locator;
    readonly sendButton: Locator;
    readonly stopButton: Locator;
    readonly scrollerViewport: Locator;
    readonly scrollerButton: Locator;
    readonly fileInput: Locator;
    readonly uploadIndicator: Locator;

    constructor(page: Page) {
        this.page = page;
        this.input = page.locator('[data-testid="chat-input"]');
        this.sendButton = page.locator('[data-testid="chat-send-button"]');
        this.stopButton = page.locator('[data-testid="chat-stop-button"]');
        this.scrollerViewport = page.locator('[data-testid="message-scroller-viewport"]');
        this.scrollerButton = page.locator('[data-testid="message-scroller-button"]');
        this.fileInput = page.locator('[data-testid="file-upload-input"]');
        this.uploadIndicator = page.locator('[data-testid="attachment-uploading-indicator"]');
    }

    /** mock 车道种入的工作区 id（`e2e/mock/helpers/auth.ts:246 MOCK_WORKSPACE_ID`）。
     *
     * <p>默认值必须是 UUID：`src/router/index.ts:610` 用 `isUuid` 守卫路由里的工作区 id，
     * 非 UUID 就判「工作区链接无效」并回列表页，聊天页因此永不挂载（症状是整个测试打满 30 s 超时）。
     * `src/lib/__tests__/uuid.spec.ts:21` 已用 `expect(isUuid("workspace-1")).toBe(false)` 钉住这条 ——
     * 错的是夹具默认值，不是产品守卫。</p>
     *
     * <p>**写字面量而不 import 夹具常量**：本 page object 同时被 `e2e/real/**` 使用，
     * 反向依赖 `e2e/mock/helpers` 会把真实链路绑到 mock 车的种子上（方向反了）。
     * 显式传 workspaceId 的调用方（`e2e/real/attachment-preview-budget.spec.ts:741/:850`）不受影响。</p>
     */
    async goto(
        sessionId?: string,
        workspaceId = "11111111-1111-4111-8111-111111111111",
    ): Promise<void> {
        const path = sessionId
            ? `/workbench/${workspaceId}/session/${sessionId}`
            : `/workbench/${workspaceId}`;
        await this.page.goto(path);
        await this.input.waitFor({ state: "visible" });
    }

    async attachFiles(files: readonly FilePayload[]): Promise<void> {
        await this.fileInput.setInputFiles(files);
    }

    async sendMessage(text: string): Promise<void> {
        await this.input.fill(text);
        await this.input.press("Enter");
    }

    messageLocator(text: string): Locator {
        return this.page.locator("text=" + text);
    }

    attachmentLocator(name: string): Locator {
        return this.page.locator('[data-testid="message-attachment"]', { hasText: name });
    }

    async scrollToTop(): Promise<void> {
        await this.scrollerViewport.evaluate((el) => {
            // Mark the movement as user initiated so auto-scroll does not restore the end.
            el.dispatchEvent(new WheelEvent("wheel", { bubbles: true, deltaY: -1 }));
            el.scrollTop = 0;
            el.dispatchEvent(new Event("scroll", { bubbles: true }));
        });
    }

    async isScrollerButtonActive(): Promise<boolean> {
        const active = await this.scrollerButton.getAttribute("data-active");
        return active === "true";
    }

    async expectScrollerButtonActive(): Promise<void> {
        await expect(this.scrollerButton).toHaveAttribute("data-active", "true");
    }

    async expectScrollerButtonInactive(): Promise<void> {
        await expect(this.scrollerButton).toHaveAttribute("data-active", "false");
    }

    async clickScrollerButton(): Promise<void> {
        await this.scrollerButton.click();
    }
}

export class I18nPage {
    readonly page: Page;

    constructor(page: Page) {
        this.page = page;
    }

    async setLanguage(locale: string): Promise<void> {
        await this.page.evaluate((value) => {
            localStorage.setItem("xihe-language", value);
        }, locale);
    }

    async getLanguage(): Promise<string | null> {
        return await this.page.evaluate(() => localStorage.getItem("xihe-language"));
    }
}
