import type { RuntimeTranslate } from "@/i18n/useT";

import { auditActionLabel, auditResourceLabel } from "../../lib/settingsDisplayLabels";

type Translate = RuntimeTranslate;

/**
 * Workspace governance-log wording for actions that are common in this read surface but were
 * not part of the older instance-audit label table.
 *
 * <p>The raw `action` / `resourceType` values remain diagnostic data: the panel puts them in
 * the expanded detail. First-screen copy never takes a snake_case token.</p>
 */
const ACTION_LABEL_KEY: Record<string, string> = {
    authorization_preset_grant_materialized: "settings.auditActionRoleDefaultsApplied",
    memory_injected: "settings.auditActionMemoryInjected",
    proxy_run_freeze: "settings.auditActionProxyRunFreeze",
    role_grant_guard_bypassed: "settings.auditActionRoleGrantBypassed",
    workspace_agent_bound: "settings.auditActionWorkspaceAgentBound",
    workspace_created: "settings.auditActionWorkspaceCreated",
};

const RESOURCE_LABEL_KEY: Record<string, string> = {
    agent_principal: "settings.auditResourceAgent",
    proxy_run_freeze: "settings.auditResourceProxyRunFreeze",
    role_grant: "settings.auditResourceRolePermission",
    workspace_member: "settings.auditResourceWorkspaceMember",
};

function normalized(value: string | null | undefined): string {
    return String(value ?? "")
        .trim()
        .toLowerCase();
}

function workspaceFallbackTranslate(t: Translate): Translate {
    return (key, named) => {
        if (key === "settings.auditUnknownAction") {
            return t("settings.workspaceAuditUnknownAction");
        }
        if (key === "settings.auditUnknownResource") {
            return t("settings.workspaceAuditUnknownResource");
        }
        return t(key, named);
    };
}

export function governanceActionLabel(t: Translate, action: string | null | undefined): string {
    const raw = normalized(action);
    const key = ACTION_LABEL_KEY[raw];
    if (key) return t(key);
    return (
        auditActionLabel(workspaceFallbackTranslate(t), raw) ||
        t("settings.workspaceAuditUnknownAction")
    );
}

export function governanceResourceLabel(
    t: Translate,
    resourceType: string | null | undefined,
): string {
    const raw = normalized(resourceType);
    const key = RESOURCE_LABEL_KEY[raw];
    if (key) return t(key);
    return (
        auditResourceLabel(workspaceFallbackTranslate(t), raw) ||
        t("settings.workspaceAuditUnknownResource")
    );
}

export const GOVERNANCE_ACTION_LABEL_KEYS = ACTION_LABEL_KEY;
export const GOVERNANCE_RESOURCE_LABEL_KEYS = RESOURCE_LABEL_KEY;
