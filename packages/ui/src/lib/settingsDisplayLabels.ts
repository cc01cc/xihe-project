import type { ConfigDomain } from "../stores/config";
import type { AuditInstanceEntry } from "../types/auditInstance";
import { DOMAIN_LABEL_KEY } from "./settingsIa";

type Translate = (key: string, named?: Record<string, unknown>) => string;

const RESOURCE_LABEL_KEY: Record<string, string> = {
    agent: "settings.auditResourceAgent",
    agent_memory: "settings.auditResourceAgentMemory",
    agent_principal: "settings.auditResourceAgentPrincipal",
    auth: "settings.auditResourceAuth",
    calendar: "settings.auditResourceCalendar",
    chat_session: "settings.auditResourceSession",
    config: "settings.auditResourceConfig",
    config_lock: "settings.auditResourceConfigLock",
    credential: "settings.auditResourceCredential",
    instance_identity: "settings.auditResourceInstanceIdentity",
    instance_manifest: "settings.auditResourceInstanceManifest",
    instance_owner: "settings.auditResourceInstanceOwner",
    mcp: "settings.auditResourceMcp",
    mcp_catalog_entry: "settings.auditResourceMcp",
    mcp_instance_server: "settings.auditResourceMcp",
    plugin: "settings.auditResourcePlugin",
    rag: "settings.auditResourceRag",
    role: "settings.auditResourceRole",
    role_binding: "settings.auditResourceRoleBinding",
    role_grant: "settings.auditResourceRoleGrant",
    run_checkpoint: "settings.auditResourceRunCheckpoint",
    scratchpad_notebook: "settings.auditResourceScratchpad",
    session: "settings.auditResourceSession",
    skill_binding: "settings.auditResourceSkillBinding",
    user: "settings.auditResourceUser",
    user_data: "settings.auditResourceUserData",
    grant: "settings.auditResourceGrant",
    workspace: "settings.auditResourceWorkspace",
    workspace_mcp_settings: "settings.auditResourceWorkspaceMcp",
};

const ACTION_LABEL_KEY: Record<string, string> = {
    agent_owner_data_access: "settings.auditActionAgentOwnerDataAccess",
    agent_principal_created: "settings.auditActionAgentPrincipalCreated",
    agent_principal_role_bind: "settings.auditActionAgentPrincipalRoleBind",
    agent_principal_role_unbind: "settings.auditActionAgentPrincipalRoleUnbind",
    agent_spawn_refused: "settings.auditActionAgentSpawnRefused",
    agent_template_archived: "settings.auditActionAgentTemplateArchived",
    agent_template_created: "settings.auditActionAgentTemplateCreated",
    agent_template_default_grants_materialized:
        "settings.auditActionAgentTemplateDefaultGrantsMaterialized",
    agent_template_saved_from_principal: "settings.auditActionAgentTemplateSavedFromPrincipal",
    agent_template_synced: "settings.auditActionAgentTemplateSynced",
    agent_template_versioned: "settings.auditActionAgentTemplateVersioned",
    authorization_preset_grant_materialized:
        "settings.auditActionAuthorizationPresetGrantMaterialized",
    config_lock_cleared: "settings.auditActionConfigLockCleared",
    config_lock_set: "settings.auditActionConfigLockSet",
    config_lock_updated: "settings.auditActionConfigLockUpdated",
    config_updated: "settings.auditActionConfigUpdated",
    credential_created: "settings.auditActionCredentialCreated",
    credential_deleted: "settings.auditActionCredentialDeleted",
    credential_replaced: "settings.auditActionCredentialReplaced",
    credential_rotated: "settings.auditActionCredentialRotated",
    instance_owner_assigned: "settings.auditActionInstanceOwnerAssigned",
    instance_owner_emergency_transferred: "settings.auditActionInstanceOwnerEmergencyTransferred",
    instance_owner_transferred: "settings.auditActionInstanceOwnerTransferred",
    mcp_server_created: "settings.auditActionMcpServerCreated",
    mcp_server_deleted: "settings.auditActionMcpServerDeleted",
    mcp_server_updated: "settings.auditActionMcpServerUpdated",
    role_grant_guard_allowed: "settings.auditActionRoleGrantGuardAllowed",
    role_grant_guard_bypassed: "settings.auditActionRoleGrantGuardBypassed",
    role_grant_guard_denied: "settings.auditActionRoleGrantGuardDenied",
    "run_checkpoint.reverted": "settings.auditActionCheckpointReverted",
    runtime_installed: "settings.auditActionRuntimeInstalled",
    runtime_uninstalled: "settings.auditActionRuntimeUninstalled",
    "session.config.updated": "settings.auditActionSessionConfigUpdated",
    "session.permissions_snapshot.frozen": "settings.auditActionPermissionsSnapshotFrozen",
    workspace_agent_default_cleared: "settings.auditActionWorkspaceAgentDefaultCleared",
    workspace_agent_default_set: "settings.auditActionWorkspaceAgentDefaultSet",
    workspace_membership_bound: "settings.auditActionWorkspaceMembershipBound",
    workspace_membership_unbound: "settings.auditActionWorkspaceMembershipUnbound",
    workspace_member_added: "settings.auditActionWorkspaceMemberAdded",
    workspace_member_removed: "settings.auditActionWorkspaceMemberRemoved",
    workspace_member_role_changed: "settings.auditActionWorkspaceMemberRoleChanged",
};

const CONFIG_KEY_LABEL_KEY: Record<string, string> = {
    allowLoopback: "settings.fieldProviderEgressAllowLoopback",
    allowPrivate: "settings.fieldProviderEgressAllowPrivate",
    allowedHosts: "settings.fieldProviderEgressAllowedHosts",
    askActionClasses: "settings.fieldApprovalAskActionClasses",
    centralTelemetryEnabled: "settings.fieldCentralTelemetryEnabled",
    chunkOverlap: "settings.fieldChunkOverlap",
    chunkSize: "settings.fieldChunkSize",
    defaultTimeoutSecs: "settings.fieldDefaultTimeoutSecs",
    defaultAgentPrincipalId: "settings.configKeyDefaultAgentPrincipalId",
    defaultParticipants: "settings.configKeyDefaultParticipants",
    instructions: "settings.fieldInstructions",
    language: "settings.language",
    levelAgent: "settings.fieldLevelAgent",
    levelCp: "settings.fieldLevelCp",
    levelRuntime: "settings.fieldLevelRuntime",
    levelUi: "settings.fieldLevelUi",
    logLevel: "settings.fieldLogLevel",
    loopErrorRunEscalate: "settings.fieldLoopErrorRunEscalate",
    loopErrorRunEscalateCeiling: "settings.fieldLoopErrorRunEscalateCeiling",
    loopErrorRunWarn: "settings.fieldLoopErrorRunWarn",
    loopRepeatEscalate: "settings.fieldLoopRepeatEscalate",
    loopRepeatEscalateCeiling: "settings.fieldLoopRepeatEscalateCeiling",
    loopRepeatRefuse: "settings.fieldLoopRepeatRefuse",
    loopRepeatWarn: "settings.fieldLoopRepeatWarn",
    loopStaleResultEscalate: "settings.fieldLoopStaleResultEscalate",
    loopStaleResultEscalateCeiling: "settings.fieldLoopStaleResultEscalateCeiling",
    loopStaleResultWarn: "settings.fieldLoopStaleResultWarn",
    loopWindowSize: "settings.fieldLoopWindowSize",
    loopWindowSizeCeiling: "settings.fieldLoopWindowSizeCeiling",
    maxTimeoutSecs: "settings.fieldMaxTimeoutSecs",
    minScore: "settings.fieldMinScore",
    mode: "settings.fieldApprovalMode",
    providerRequestFingerprintEnabled: "settings.fieldProviderRequestFingerprint",
    profile: "settings.configKeyModelProfile",
    runMaxElapsedSeconds: "settings.fieldRunMaxElapsedSeconds",
    runMaxElapsedSecondsCeiling: "settings.fieldRunMaxElapsedSecondsCeiling",
    runMaxTokens: "settings.fieldRunMaxTokens",
    runMaxTokensCeiling: "settings.fieldRunMaxTokensCeiling",
    runMaxTurns: "settings.fieldRunMaxTurns",
    runMaxTurnsCeiling: "settings.fieldRunMaxTurnsCeiling",
    systemToolTimeoutS: "settings.fieldSystemToolTimeout",
    theme: "settings.fieldTheme",
    toolOutputLimitBytes: "settings.fieldToolOutputLimit",
    topK: "settings.fieldTopK",
    useRegistry: "settings.fieldUseRegistry",
    useSupervisor: "settings.fieldUseSupervisor",
    userName: "settings.fieldUserName",
    workersDir: "settings.fieldWorkersDir",
};

/**
 * Unknown audit values stay recognizable without exposing snake_case:
 * `foo_bar` becomes `foo bar`, while known acronyms such as `MCP` keep their case.
 */
export function humanizeTechnicalToken(value: string | null | undefined): string {
    const spaced = String(value ?? "")
        .trim()
        .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
        .replace(/[._/-]+/g, " ")
        .replace(/\s+/g, " ")
        .trim();
    if (!spaced) return "";
    return spaced
        .split(" ")
        .map((word) => (/^[A-Z0-9]{2,}$/.test(word) ? word : word.toLowerCase()))
        .join(" ");
}

export function auditResourceLabel(t: Translate, resourceType: string | null | undefined): string {
    const raw = String(resourceType ?? "").trim();
    const key = RESOURCE_LABEL_KEY[raw.toLowerCase()];
    if (key) return t(key);
    const token = humanizeTechnicalToken(raw);
    return token ? t("settings.auditUnknownResource", { value: token }) : "";
}

export function auditActionLabel(t: Translate, action: string | null | undefined): string {
    const raw = String(action ?? "").trim();
    const key = ACTION_LABEL_KEY[raw.toLowerCase()];
    if (key) return t(key);
    const token = humanizeTechnicalToken(raw);
    return token ? t("settings.auditUnknownAction", { value: token }) : "";
}

export function configKeyLabel(t: Translate, key: string | null | undefined): string {
    const raw = String(key ?? "").trim();
    if (!raw) return "";
    const parts = raw.split(".");
    const leaf = parts[parts.length - 1] ?? raw;
    const labelKey = CONFIG_KEY_LABEL_KEY[raw] ?? CONFIG_KEY_LABEL_KEY[leaf];
    if (labelKey) return t(labelKey);
    const token = humanizeTechnicalToken(raw);
    return token ? t("settings.auditUnknownConfigKey", { value: token }) : "";
}

export function configDomainLabel(t: Translate, domain: string | null | undefined): string {
    const raw = String(domain ?? "").trim();
    if (!raw) return "";
    const key = DOMAIN_LABEL_KEY[raw as ConfigDomain];
    return key ? t(key) : humanizeTechnicalToken(raw);
}

export function shortOpaqueId(value: string | null | undefined): string {
    const raw = String(value ?? "").trim();
    if (!raw) return "";
    const isUuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(raw);
    // UUIDs are opaque, so their tail carries the same information as any other slice.
    // Human-readable slugs ("proxy_run_freeze_connection") must not lose their head: `…nnection`
    // reads as a broken word, so long slugs are truncated at the end instead.
    if (isUuid) return `…${raw.slice(-8)}`;
    return raw.length > 32 ? `${raw.slice(0, 28)}…` : raw;
}

export function auditEntryTypeLabel(t: Translate, entry: AuditInstanceEntry): string {
    return entry.entryType === "config_audit"
        ? t("settings.auditInstanceConfigChange")
        : auditResourceLabel(t, entry.resourceType);
}

export function auditEntryTitle(t: Translate, entry: AuditInstanceEntry): string {
    return entry.entryType === "config_audit"
        ? configKeyLabel(t, entry.configKey) || auditActionLabel(t, entry.action)
        : auditActionLabel(t, entry.action);
}

export function auditEntryReference(t: Translate, entry: AuditInstanceEntry): string {
    return entry.entryType === "config_audit"
        ? configDomainLabel(t, entry.domain)
        : shortOpaqueId(entry.resourceId);
}
