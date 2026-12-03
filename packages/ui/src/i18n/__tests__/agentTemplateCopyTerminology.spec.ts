import { describe, expect, it } from "vitest";
import { i18n } from "../index";

/**
 * task-1132 / A-07：设置 › 智能体配置页面的中文正文不得夹英文技术词。
 *
 * <p>A 段读数（09-09-settings-agent-config.png + locale 值）：`principal`、`provider secret`、
 * `System prompt`、`Provider（可选）`、`Model（可选）` 直接出现在中文句子/表单标签里。
 * 用户读到的应是「智能体主体 / 提供方密钥 / 系统提示词 / 提供方 / 模型」。</p>
 *
 * <p>只扫本页实际使用的键（`AgentTemplatesPanel`），不扫整个 settings 命名空间：
 * 模型配置等页面另有自己的「Provider」上下文，混进来会变成跨页面的改名运动。</p>
 */
const KEYS = [
    "agentTemplatesHeading",
    "agentTemplateSnapshotNote",
    "agentTemplatePrompt",
    "agentTemplateProvider",
    "agentTemplateModel",
    "agentTemplateRequired",
    "agentTemplateDeleted",
] as const;

describe("task-1132 A-07：智能体模板页中文术语", () => {
    it("zh-CN 不含 principal / provider secret / System prompt / Provider / Model", () => {
        const message = i18n.global.getLocaleMessage("zh-Hans") as Record<string, any>;
        const offenders = KEYS.map((key) => [key, String(message.settings?.[key] ?? "")] as const)
            .filter(([, value]) =>
                /principal|provider secret|System prompt|Provider|Model/i.test(value),
            )
            .map(([key, value]) => `${key} = ${JSON.stringify(value)}`);
        expect(offenders).toEqual([]);
    });

    it("zh-CN 使用裁定后的用户词", () => {
        const message = i18n.global.getLocaleMessage("zh-Hans") as Record<string, any>;
        expect(message.settings.agentTemplateSnapshotNote).toContain("智能体主体");
        expect(message.settings.agentTemplateSnapshotNote).toContain("提供方密钥");
        expect(message.settings.agentTemplatePrompt).toBe("系统提示词");
        expect(message.settings.agentTemplateProvider).toBe("提供方（可选）");
        expect(message.settings.agentTemplateModel).toBe("模型（可选）");
    });
});
