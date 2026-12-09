import type { ConfigDomain } from "../stores/config";
import type { AuditInstanceEntry } from "../types/auditInstance";
import { DOMAIN_LABEL_KEY } from "./settingsIa";

type Translate = (key: string) => string;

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
    run_checkpoint: "settings.auditResourceRunCheckpoint",
    scratchpad_notebook: "settings.auditResourceScratchpad",
    session: "settings.auditResourceSession",
    skill_binding: "settings.auditResourceSkillBinding",
    user: "settings.auditResourceUser",
    user_data: "settings.auditResourceUserData",
    workspace: "settings.auditResourceWorkspace",
    workspace_mcp_settings: "settings.auditResourceWorkspaceMcp",
};

const ACTION_LABEL_KEY: Record<string, string> = {
    agent_owner_data_access: "settings.auditActionAgentOwnerDataAccess",
    agent_spawn_refused: "settings.auditActionAgentSpawnRefused",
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
    "run_checkpoint.reverted": "settings.auditActionCheckpointReverted",
    "session.config.updated": "settings.auditActionSessionConfigUpdated",
    "session.permissions_snapshot.frozen": "settings.auditActionPermissionsSnapshotFrozen",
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
    return key ? t(key) : humanizeTechnicalToken(raw);
}

export function auditActionLabel(t: Translate, action: string | null | undefined): string {
    const raw = String(action ?? "").trim();
    const key = ACTION_LABEL_KEY[raw.toLowerCase()];
    return key ? t(key) : humanizeTechnicalToken(raw);
}

export function configKeyLabel(t: Translate, key: string | null | undefined): string {
    const raw = String(key ?? "").trim();
    if (!raw) return "";
    const parts = raw.split(".");
    const leaf = parts[parts.length - 1] ?? raw;
    const labelKey = CONFIG_KEY_LABEL_KEY[raw] ?? CONFIG_KEY_LABEL_KEY[leaf];
    return labelKey ? t(labelKey) : humanizeTechnicalToken(raw);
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
    return isUuid || raw.length > 12 ? `…${raw.slice(-8)}` : raw;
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
