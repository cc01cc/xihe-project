import { describe, expect, it } from "vitest";
import { i18n } from "../../../i18n";
import {
    governanceActionLabel,
    governanceResourceLabel,
    GOVERNANCE_ACTION_LABEL_KEYS,
    GOVERNANCE_RESOURCE_LABEL_KEYS,
} from "../workspaceGovernanceLogLabels";

const t = (key: string) => i18n.global.t(key);

/**
 * The workspace governance API returns raw `audit_logs.action` / `resource_type` values.
 * These are the values observed on the real audit tab in stack-6; each one must keep an
 * explicit, user-facing label so it cannot regress to a technical fallback.
 */
const OBSERVED_GOVERNANCE_VALUES = [
    ["memory_injected", "agent_memory", "注入智能体记忆", "智能体记忆"],
    ["proxy_run_freeze", "proxy_run_freeze", "固定本次运行的模型连接", "运行连接选择"],
    ["workspace_agent_bound", "agent_principal", "绑定工作区智能体", "智能体"],
    ["role_grant_guard_bypassed", "role_grant", "授予角色（已跳过校验）", "角色权限"],
    ["authorization_preset_grant_materialized", "grant", "应用角色默认权限", "授权"],
    ["workspace_created", "workspace", "创建工作区", "工作区"],
    ["workspace_membership_bound", "workspace_member", "绑定工作区成员", "工作区成员"],
] as const;

describe("workspace governance-log labels", () => {
    it.each(OBSERVED_GOVERNANCE_VALUES)(
        "%s / %s has explicit user-facing labels",
        (action, resourceType, expectedAction, expectedResource) => {
            expect(GOVERNANCE_ACTION_LABEL_KEYS[action] || "shared").toBeTruthy();
            expect(governanceActionLabel(t, action)).toBe(expectedAction);
            expect(governanceResourceLabel(t, resourceType)).toBe(expectedResource);
            expect(governanceActionLabel(t, action)).not.toContain("_");
            expect(governanceResourceLabel(t, resourceType)).not.toContain("_");
        },
    );

    it("keeps every local governance label key unique and non-empty", () => {
        const keys = [
            ...Object.values(GOVERNANCE_ACTION_LABEL_KEYS),
            ...Object.values(GOVERNANCE_RESOURCE_LABEL_KEYS),
        ];
        expect(new Set(keys).size).toBe(keys.length);
        for (const key of keys) expect(t(key).trim()).not.toBe("");
    });

    it("uses a readable fallback for a future action instead of '未知操作（snake_case）'", () => {
        expect(governanceActionLabel(t, "future_governance_event")).toBe("其他治理操作");
        expect(governanceResourceLabel(t, "future_resource_type")).toBe("其他资源");
        expect(governanceActionLabel(t, "future_governance_event")).not.toContain(
            "future governance event",
        );
        expect(governanceResourceLabel(t, "future_resource_type")).not.toContain(
            "future resource type",
        );
    });

    it("falls back for empty values without rendering an empty label", () => {
        expect(governanceActionLabel(t, null)).toBe("其他治理操作");
        expect(governanceResourceLabel(t, "   ")).toBe("其他资源");
    });
});
