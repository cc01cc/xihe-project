/**
 * Mock data for the real-component UI preview (`preview.html`).
 *
 * Every object below is typed against the **product** types (`src/types/*`,
 * `src/composables/api.ts`, `src/services/apiRequestTemplates.ts`) so the shapes
 * cannot drift from the real contract while staying 100% offline: the preview never
 * calls `/api/v1/**`. Field names mirror `docs/api/openapi.yaml`; nothing here is
 * invented locally.
 */

/**
 * 预览夹具的**唯一入口**：按主题拆成三个同目录模块后，这里保持原来的导出面。
 * 消费方（`preview/main.ts` 与各预览页）继续 `from "../mockData"` 取用，路径与名字都不变。
 */
export {
    PREVIEW_WORKSPACE_ID,
    PREVIEW_SESSION_ID,
    mockSessions,
    mockParticipants,
    mockParticipantCapabilities,
    mockConversation,
    mockMessageSamples,
    mockSuccessToolCall,
    mockRefusedToolCall,
    mockAgents,
    mockAgentRoleBindings,
    mockAgentRoleCapByAgent,
    mockMemories,
} from "./mockDataCore";
export {
    mockConnections,
    mockApiTypes,
    mockRequestTemplates,
    mockCredentials,
    mockRoles,
    mockBindings,
} from "./mockDataProviders";
export {
    PREVIEW_FINGERPRINT_RUN_ID,
    PREVIEW_FINGERPRINT_BASELINE_ID,
    mockProviderFingerprintView,
    mockProviderFingerprintDiff,
    mockProviderFingerprintNotCaptured,
    mockProviderFingerprintError,
    mockChatRunStatus,
    mockChatRunStatusUnrecorded,
    mockSessionMonitor,
    LONG_UUID,
    LONG_RUN_ID,
    mockLongArgsToolCall,
    mockLongOutputToolCall,
    mockLongErrorToolCall,
    mockLongRefusalToolCall,
    mockLongWindowsPathToolCall,
    mockLongWrapProbeToolCall,
    mockLongToolCalls,
} from "./mockDataFingerprint";
