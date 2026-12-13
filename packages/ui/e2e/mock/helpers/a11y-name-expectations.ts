/**
 * task-762 基线差分台账（EXPECTED_BASELINE_DELTAS）。
 *
 * <p>由 `a11y-name-snapshot.spec.ts` 拆分而来。
 */
import type { ExpectedFaceDeltas } from "./a11y-name-fixtures";

export const EXPECTED_BASELINE_DELTAS: Record<string, ExpectedFaceDeltas> = {
    "01-session-list": {
        "zh-CN": [
            {
                from: { role: "button", name: "收起导航面板" },
                to: { role: "button", name: "收起全局导航" },
            },
            {
                from: { role: "button", name: "收起导航面板" },
                to: { role: "button", name: "收起导航面板 · 会话面板" },
            },
        ],
        "en-US": [
            {
                from: { role: "button", name: "Collapse navigation panel" },
                to: { role: "button", name: "Collapse global navigation" },
            },
            {
                from: { role: "button", name: "Collapse navigation panel" },
                to: { role: "button", name: "Collapse navigation panel · Sessions panel" },
            },
        ],
    },
    "02-chat-composer": {
        "zh-CN": [
            { from: { role: "button", name: "发送" }, to: { role: "button", name: "发送消息" } },
            {
                from: { role: "button", name: "关闭 a11y names" },
                to: { role: "button", name: "关闭 对话" },
            },
            {
                from: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复",
                },
                to: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复 · 输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                },
            },
            { from: { role: "button", name: "重试" } },
            { from: { role: "combobox", name: "发送" }, to: { role: "combobox", name: "发送给" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "对话" } },
            { to: { role: "button", name: "新建文件" } },
            { to: { role: "button", name: "上传文件" } },
            { to: { role: "button", name: "Enter 发送 · Shift+Enter 换行" } },
        ],
        "en-US": [
            {
                from: { role: "button", name: "Close a11y names" },
                to: { role: "button", name: "Close Chat" },
            },
            {
                from: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply",
                },
                to: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply · Type to search · ↑↓ to choose · Enter to confirm · Tab to complete · Esc to close",
                },
            },
            {
                from: { role: "button", name: "Send" },
                to: { role: "button", name: "Send message" },
            },
            { from: { role: "button", name: "Retry" } },
            { from: { role: "combobox", name: "Send" }, to: { role: "combobox", name: "To" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "Chat" } },
            { to: { role: "button", name: "New file" } },
            { to: { role: "button", name: "Upload file" } },
            { to: { role: "button", name: "Enter to send · Shift+Enter for a newline" } },
        ],
    },
    "03-to-assignment": {
        "zh-CN": [
            { from: { role: "button", name: "发送" }, to: { role: "button", name: "发送消息" } },
            {
                from: { role: "button", name: "关闭 a11y names" },
                to: { role: "button", name: "关闭 对话" },
            },
            {
                from: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复",
                },
                to: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复 · 输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                },
            },
            { from: { role: "button", name: "重试" } },
            { from: { role: "combobox", name: "发送" }, to: { role: "combobox", name: "发送给" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "对话" } },
            { to: { role: "button", name: "新建文件" } },
            { to: { role: "button", name: "上传文件" } },
            { to: { role: "button", name: "Enter 发送 · Shift+Enter 换行" } },
        ],
        "en-US": [
            {
                from: { role: "button", name: "Close a11y names" },
                to: { role: "button", name: "Close Chat" },
            },
            {
                from: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply",
                },
                to: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply · Type to search · ↑↓ to choose · Enter to confirm · Tab to complete · Esc to close",
                },
            },
            {
                from: { role: "button", name: "Send" },
                to: { role: "button", name: "Send message" },
            },
            { from: { role: "button", name: "Retry" } },
            { from: { role: "combobox", name: "Send" }, to: { role: "combobox", name: "To" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "Chat" } },
            { to: { role: "button", name: "New file" } },
            { to: { role: "button", name: "Upload file" } },
            { to: { role: "button", name: "Enter to send · Shift+Enter for a newline" } },
        ],
    },
    "04-members": {
        "zh-CN": [
            { from: { role: "button", name: "更多操作" } },
            { from: { role: "button", name: "更多操作" } },
            { from: { role: "button", name: "在工作区「Mock Workspace」新建会话" } },
            { from: { role: "button", name: "Mock Workspace" } },
            { from: { role: "textbox", name: "搜索会话" } },
            { to: { role: "button", name: "添加第一个成员" } },
        ],
        "en-US": [
            { from: { role: "button", name: "More actions" } },
            { from: { role: "button", name: "More actions" } },
            {
                from: {
                    role: "button",
                    name: "New session in workspace “Mock Workspace”",
                },
            },
            { from: { role: "button", name: "Mock Workspace" } },
            { from: { role: "textbox", name: "Search sessions" } },
            { to: { role: "button", name: "Add the first member" } },
        ],
    },
    "05-settings-provider": {
        "zh-CN": [
            {
                from: { role: "button", name: "实例配置 15 个入口" },
                to: { role: "button", name: "实例配置 18 个入口" },
            },
            {
                from: { role: "button", name: "收起导航面板" },
                to: { role: "button", name: "收起全局导航" },
            },
            { from: { role: "button", name: "+ 新建模板" } },
        ],
        "en-US": [
            {
                from: { role: "button", name: "Instance settings 15 entries" },
                to: { role: "button", name: "Instance settings 18 entries" },
            },
            {
                from: { role: "button", name: "Collapse navigation panel" },
                to: { role: "button", name: "Collapse global navigation" },
            },
            { from: { role: "button", name: "+ New template" } },
        ],
    },
    "06-approval": {
        "zh-CN": [
            {
                from: { role: "button", name: "关闭 a11y names" },
                to: { role: "button", name: "关闭 对话" },
            },
            {
                from: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复",
                },
                to: {
                    role: "button",
                    name: "仅通知所选参与者（相当于 @，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复 · 输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                },
            },
            { from: { role: "combobox", name: "发送" }, to: { role: "combobox", name: "发送给" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "对话" } },
            { from: { role: "button", name: "重试" } },
            { to: { role: "button", name: "新建文件" } },
            { to: { role: "button", name: "上传文件" } },
            { to: { role: "button", name: "Enter 发送 · Shift+Enter 换行" } },
        ],
        "en-US": [
            {
                from: { role: "button", name: "Close a11y names" },
                to: { role: "button", name: "Close Chat" },
            },
            {
                from: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply",
                },
                to: {
                    role: "button",
                    name: "Notifies the selected participants only (like @, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply · Type to search · ↑↓ to choose · Enter to confirm · Tab to complete · Esc to close",
                },
            },
            { from: { role: "combobox", name: "Send" }, to: { role: "combobox", name: "To" } },
            { from: { role: "tab", name: "a11y names" }, to: { role: "tab", name: "Chat" } },
            { from: { role: "button", name: "Retry" } },
            { to: { role: "button", name: "New file" } },
            { to: { role: "button", name: "Upload file" } },
            { to: { role: "button", name: "Enter to send · Shift+Enter for a newline" } },
        ],
    },
    "07-runtime-environment": {
        "zh-CN": [
            { from: { role: "button", name: "更多操作" } },
            { from: { role: "button", name: "更多操作" } },
            { from: { role: "button", name: "在工作区「Mock Workspace」新建会话" } },
            { from: { role: "button", name: "Mock Workspace" } },
            { from: { role: "textbox", name: "搜索会话" } },
        ],
        "en-US": [
            { from: { role: "button", name: "More actions" } },
            { from: { role: "button", name: "More actions" } },
            {
                from: {
                    role: "button",
                    name: "New session in workspace “Mock Workspace”",
                },
            },
            { from: { role: "button", name: "Mock Workspace" } },
            { from: { role: "textbox", name: "Search sessions" } },
        ],
    },
};
