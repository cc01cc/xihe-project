import { describe, expect, it } from "vitest";
import { i18n } from "../../../i18n";

function settingsDescription(locale: "zh-Hans" | "en"): string {
    const messages = i18n.global.getLocaleMessage(locale) as {
        workspace?: { settingsDesc?: unknown };
    };
    return String(messages.workspace?.settingsDesc ?? "");
}

describe("workspace settings resource copy (task-1852)", () => {
    it("describes the current IA instead of promising every resource lives in Resources", () => {
        const zh = settingsDescription("zh-Hans");

        expect(zh).toContain("配置按 实例 / 工作区默认 / 个人 分层");
        expect(zh).toContain("MCP 开关和技能在本页页签中维护");
        expect(zh).toContain("凭据在资源区（「资源」页）");
        expect(zh).toContain("知识库暂不可用");
        expect(zh).toContain("实例层和个人层配置请前往全局「设置」");
        expect(zh).not.toMatch(/资源（MCP|统一在资源区/);
    });

    it("keeps the English description aligned with the same surface split", () => {
        const en = settingsDescription("en");

        expect(en).toContain("instance, workspace-default, and personal layers");
        expect(en).toContain("MCP switches and skills in this page's tabs");
        expect(en).toContain("credentials in Resources");
        expect(en).toContain("Knowledge bases are not available yet");
        expect(en).toContain("instance or personal settings in global Settings");
        expect(en).not.toMatch(/resources \(MCP|live in the resources module/i);
    });
});
