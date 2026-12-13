/**
 * 预览 mock 的**连接 / 凭据 / 请求模板 / 角色**夹具。
 *
 * <p>ProviderHub、凭据页、模板页与角色页的离线数据面。</p>
 *
 * <p>从 `preview/mockData.ts` 按主题拆出（原文件只保留再导出，消费方 import 路径不变）。</p>
 */
import type { CredentialSummary } from "../types";

import type { ApiTypePair, ProviderConnection } from "../types/providerConnection";
import type { ApiBindingSet, ApiPreset } from "../composables/api";
import { PREVIEW_WORKSPACE_ID } from "./mockDataCore";
import type { ApiRequestTemplate } from "../services/apiRequestTemplates";

export const mockConnections: ProviderConnection[] = [
    {
        id: "conn-anthropic",
        providerId: "anthropic",
        connectionKey: "anthropic-primary",
        apiTypeId: "anthropic.messages",
        apiTypeVersion: 1,
        operation: "chat",
        label: "生产",
        scope: "WORKSPACE",
        workspaceId: PREVIEW_WORKSPACE_ID,
        baseUrl: "https://api.anthropic.com",
        modelDiscovery: "remote-models",
        manualModels: [],
        hasKey: true,
        maskedKey: "sk-ant-••••7f2c",
        enabled: true,
        status: "READY",
        lastVerifiedAt: "2026-11-03T09:50:00Z",
        lastErrorCode: null,
        revision: 4,
    },
    {
        id: "conn-zhipu",
        providerId: "zhipu",
        connectionKey: "zhipu-glm",
        apiTypeId: "openai.chat-completions",
        apiTypeVersion: 2,
        operation: "chat",
        label: "智谱 GLM",
        scope: "USER",
        ownerId: "3c55d2b0-0000-4000-8000-0000000000b1",
        baseUrl: "https://open.bigmodel.cn/api/paas/v4",
        modelDiscovery: "curated",
        manualModels: ["glm-4.6"],
        hasKey: true,
        maskedKey: "••••1a9d",
        enabled: true,
        status: "INVALID_CREDENTIALS",
        lastVerifiedAt: "2026-11-03T09:41:00Z",
        lastErrorCode: "PROVIDER_CREDENTIAL_INVALID",
        revision: 2,
    },
    {
        id: "conn-local",
        providerId: "custom",
        connectionKey: "local-vllm",
        apiTypeId: "openai.chat-completions",
        apiTypeVersion: 2,
        operation: "chat",
        label: "本地 vLLM",
        scope: "WORKSPACE",
        workspaceId: PREVIEW_WORKSPACE_ID,
        baseUrl: "http://127.0.0.1:8000/v1",
        modelDiscovery: "manual",
        manualModels: ["qwen3-32b"],
        hasKey: false,
        enabled: false,
        status: "UNVERIFIED",
        lastVerifiedAt: null,
        lastErrorCode: null,
        revision: 1,
    },
];

export const mockApiTypes: ApiTypePair[] = [
    { apiTypeId: "anthropic.messages", version: 1, defaultBaseUrl: "https://api.anthropic.com" },
    {
        apiTypeId: "openai.chat-completions",
        version: 2,
        defaultBaseUrl: "https://api.openai.com/v1",
    },
    { apiTypeId: "openai.embeddings", version: 1, defaultBaseUrl: "https://api.openai.com/v1" },
];

/** `ApiRequestTemplate` (services/apiRequestTemplates.ts) — draft / published rows. */
export const mockRequestTemplates: ApiRequestTemplate[] = [
    {
        id: "tpl-msg-1",
        version: 3,
        name: "Anthropic Messages · 工具调用",
        description: "把 xihe 工具面映射到 messages.tools；草稿改了 stop_reason 解析。",
        apiTypeId: "anthropic.messages",
        apiTypeVersion: 1,
        bodySource: '{"model":"{{model}}","messages":{{messages}},"tools":{{tools}}}',
        status: "draft",
    },
    {
        id: "tpl-msg-1",
        version: 2,
        name: "Anthropic Messages · 工具调用",
        apiTypeId: "anthropic.messages",
        apiTypeVersion: 1,
        bodySource: '{"model":"{{model}}","messages":{{messages}}}',
        status: "published",
    },
    {
        id: "tpl-emb-1",
        version: 1,
        name: "Embeddings · 批量",
        description: "批量 96 条一次请求。",
        apiTypeId: "openai.embeddings",
        apiTypeVersion: 1,
        bodySource: '{"model":"{{model}}","input":{{inputs}}}',
        status: "published",
    },
];

/** `CredentialSummary`/`Credential` row (sanitized metadata only — never a value). */
export const mockCredentials: CredentialSummary[] = [
    {
        id: "cred-1",
        label: "Anthropic 生产密钥",
        kind: "token",
        deliveryTier: "lease",
        ownerType: "WORKSPACE",
        ownerId: PREVIEW_WORKSPACE_ID,
        status: "active",
        fingerprint: "sha256:9c1f…47ab",
        revision: 4,
        createdAt: "2026-09-14T03:12:00Z",
        replacedAt: "2026-11-01T07:40:00Z",
        referenceCount: 2,
    },
    {
        id: "cred-2",
        label: "智谱个人密钥",
        kind: "token",
        deliveryTier: "reveal",
        ownerType: "USER",
        ownerId: "3c55d2b0-0000-4000-8000-0000000000b1",
        status: "active",
        fingerprint: "sha256:31be…08d2",
        revision: 2,
        createdAt: "2026-10-02T11:00:00Z",
        replacedAt: null,
        referenceCount: 1,
    },
    {
        id: "cred-3",
        label: "旧 OpenRouter",
        kind: "token",
        deliveryTier: "reveal",
        ownerType: "USER",
        ownerId: "3c55d2b0-0000-4000-8000-0000000000b2",
        status: "disabled",
        fingerprint: "sha256:77af…c015",
        revision: 1,
        createdAt: "2026-08-08T09:30:00Z",
        replacedAt: null,
        referenceCount: 0,
    },
];

export const mockRoles: ApiPreset[] = [
    {
        id: "role-instance-admin",
        name: "instance-admin",
        displayName: "实例管理员",
        description: "实例级全部能力；含凭据与角色绑定管理。",
        system: true,
        atoms: [
            {
                name: "instance.settings.write",
                scopeClass: "instance",
                capability: true,
                resource: "settings",
            },
            {
                name: "credentials.manage",
                scopeClass: "both",
                capability: true,
                resource: "credential",
            },
        ],
        bindingCount: 1,
    },
    {
        id: "role-workspace-owner",
        name: "workspace-owner",
        displayName: "工作区所有者",
        description: "工作区内全部能力，不跨工作区。",
        system: false,
        atoms: [
            {
                name: "workspace.file.write",
                scopeClass: "both",
                capability: true,
                resource: "file",
            },
            {
                name: "workspace.agent.manage",
                scopeClass: "both",
                capability: true,
                resource: "agent",
            },
        ],
        bindingCount: 2,
    },
    {
        id: "role-viewer",
        name: "viewer",
        displayName: "只读",
        description: null,
        system: false,
        atoms: [
            { name: "workspace.file.read", scopeClass: "both", capability: true, resource: "file" },
        ],
        bindingCount: 0,
    },
];

export const mockBindings: ApiBindingSet = {
    scopeType: "workspace",
    scopeId: PREVIEW_WORKSPACE_ID,
    bindings: [
        {
            id: "bind-1",
            subjectType: "user",
            subjectId: "3c55d2b0-0000-4000-8000-0000000000b1",
            roleId: "role-workspace-owner",
            roleName: "workspace-owner",
            grantedBy: "system:instance-admin",
            grantedAt: "2026-09-01T00:00:00Z",
        },
        {
            id: "bind-2",
            subjectType: "agent",
            subjectId: "7a10c3e0-0000-4000-8000-0000000000a1",
            roleId: "role-viewer",
            roleName: "viewer",
            grantedBy: "3c55d2b0-0000-4000-8000-0000000000b1",
            grantedAt: "2026-10-21T08:05:00Z",
        },
    ],
};

/* ------------------------------------------------------------------ *
 * Provider-request fingerprint block (`SessionMonitorPanel`).
 * Shapes mirror the OpenAPI `ProviderRequestFingerprint*` schemas; the panel receives
 * these through its fetch seam, so the preview stays offline.
 * ------------------------------------------------------------------ */
