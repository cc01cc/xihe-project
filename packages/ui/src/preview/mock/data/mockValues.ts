/**
 * 单页稿的**示例值表** —— 产品 schema catalog 里每个可见字段一份真实感取值（禁占位）。
 *
 * 值域纪律：enum 字段的值必须 ∈ SCHEMA_CATALOG options（对账脚本逐键校验）；
 * 文案用产品语境真实样例（连接名 / 模型名 / 路径），不写 xxx / lorem / placeholder。
 * model-config 无 config-schema（CP 侧专用面板承载），其示例值仍由本表提供。
 */

import { apiRequestTemplateEntries } from "./apiRequestTemplates";

/** 合并域内展开原各域的夹具值（避免同一 key 写三份字面量）。 */
const MODEL_PROFILE_VALUES = {
    "profile.providerId": "anthropic",
    "profile.connectionKey": "conn-claude-primary",
    "profile.model": "claude-sonnet-4-5",
    "imageProfile.providerId": "openai",
    "imageProfile.connectionKey": "conn-image-primary",
    "imageProfile.model": "gpt-image-1",
    imageProvider: "openai",
    modelParams: {
        "claude-sonnet-4-5": { maxTokens: 8192, temperature: 0.2 },
        "gpt-image-1": { maxTokens: 4096, timeout: 60 },
    },
};

const MODEL_TEMPLATE_VALUES = {
    ...apiRequestTemplateEntries(),
    // 并入 model-config 的另外两个模板键（CP schema 要求存在且非空）。
    connectionDefaultTemplates: JSON.stringify({}),
    providerModelBindings: JSON.stringify({}),
};

const AGENT_TEMPLATE_VALUES = {
    // CP 配置键是 `agent-config.presets`，本表必须与产品 schema catalog 同步；
    // 字段形态对齐 config-schemas/agent-config.json $defs.preset。
    presets: [
        {
            id: "6f1c0d2e-3a4b-4c5d-8e9f-0a1b2c3d4e5f",
            name: "编码助手",
            permissions: [
                { actionClass: "file_read", resource: "workspace-1" },
                { actionClass: "file_write", resource: "workspace-1" },
            ],
        },
        {
            id: "7a2d1e3f-4b5c-4d6e-9f0a-1b2c3d4e5f6a",
            name: "评审员",
            permissions: [{ actionClass: "file_read", resource: "workspace-1" }],
        },
    ],
    templates: [
        {
            id: "8b3e2f4a-5c6d-4e7f-8a9b-0c1d2e3f4a5b",
            name: "默认任务模板",
            description: "PLAN-0414 默认模板。",
            systemPrompt: "先读后写，改动最小化。",
            toolMode: "workspace",
            presetId: "6f1c0d2e-3a4b-4c5d-8e9f-0a1b2c3d4e5f",
        },
        {
            id: "9c4f3a5b-6d7e-4f8a-9b0c-1d2e3f4a5b6c",
            name: "变更评审模板",
            description: "变更评审用。",
            systemPrompt: "只指出问题，不改代码。",
            toolMode: "workspace",
            presetId: "7a2d1e3f-4b5c-4d6e-9f0a-1b2c3d4e5f6a",
        },
    ],
};

export const MOCK_VALUES: Record<string, Record<string, unknown>> = {
    "agent-profile": {
        userName: "xihe-operator",
    },
    "agent-config": {
        useRegistry: "true",
        useSupervisor: "true",
        providerRequestFingerprintEnabled: "true",
        workersDir: ".xihe/workers",
        instructions:
            "你是 Xihe 工作区内的编码助手。优先使用 workspace 工具读写文件；\n" +
            "执行 shell 前说明目的；单次工具输出超过上限时先落盘再摘要。",
        systemToolTimeoutS: 120,
        toolOutputLimitBytes: 1048576,
        runMaxTurns: 40,
        runMaxElapsedSeconds: 900,
        runMaxTokens: 200000,
        runMaxTurnsCeiling: 200,
        runMaxElapsedSecondsCeiling: 7200,
        runMaxTokensCeiling: 1000000,
        // catalog 新增字段必须同批补值，否则覆盖门会红。
        budgetAccounting: "growth",
        loopRepeatWarn: 3,
        loopRepeatRefuse: 6,
        loopRepeatEscalate: 4,
        loopErrorRunWarn: 2,
        loopErrorRunEscalate: 3,
        loopStaleResultWarn: 2,
        loopStaleResultEscalate: 3,
        loopWindowSize: 8,
        loopRepeatEscalateCeiling: 8,
        loopErrorRunEscalateCeiling: 6,
        loopStaleResultEscalateCeiling: 6,
        loopWindowSizeCeiling: 16,
        wakeChainMaxDepth: 4,
        maxConcurrentRunsPerSession: 2,
        delegationMaxCountCeiling: 12,
        delegationMaxDepthCeiling: 4,
        loopExemptTools: ["workspace.read_file", "workspace.list_dir", "workspace.stat"],
        // catalog 新增字段必须同批补值，否则覆盖门会红。默认智能体是「调用方没给
        // agentPrincipalId、工作区也没默认绑定」时的兜底主体，取值形态同 defaultParticipants 的主体 id。
        defaultAgentPrincipalId: "3a2b1c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d",
        // 独立会话默认参与者（数组键，schema 为 json）——
        // 新增 schema 字段必须同批补 mock 取值，否则覆盖门会红。
        defaultParticipants: [
            {
                principalKind: "AGENT",
                principalId: "2f1c6d3e-4a5b-4c7d-8e9f-0a1b2c3d4e5f",
                role: "MEMBER",
                wakePolicy: "MENTION",
                respondPolicy: "WHEN_MENTIONED",
                deliveryDefaults: ["to"],
            },
        ],
        ...AGENT_TEMPLATE_VALUES,
    },
    "approval-policy": {
        mode: "manual",
        askActionClasses: ["file.write", "shell.exec", "network.egress"],
    },
    "model-config": {
        "defaults.fingerprintEnabled": true,
        "defaults.softThresholdPct": 0.72,
        "defaults.hardThresholdPct": 0.9,
        "defaults.keepRecentMessages": 6,
        "defaults.agentsMdMaxBytes": 65536,
        "defaults.envMaxBytes": 16384,
        "defaults.maxInputTokens": 128000,
        "defaults.pruneWindowChars": 24000,
        "defaults.recoveryBand": 0.1,
        "defaults.maxConsecutiveIneffective": 3,
        "defaults.summaryProvider": "llm",
        "defaults.summaryModel": "gpt-4o-mini",
        "defaults.summaryTimeoutMs": 30000,
        models: {
            "anthropic/claude-sonnet-4-5": { softThresholdPct: 0.75, hardThresholdPct: 0.92 },
            "openai/gpt-4o": { softThresholdPct: 0.7, hardThresholdPct: 0.9 },
        },
        // 面板吃整块 JSON（schema 是 dotted 键），两个编辑器各要一份聚合值。
        defaults: {
            fingerprintEnabled: true,
            softThresholdPct: 0.72,
            hardThresholdPct: 0.9,
            keepRecentMessages: 6,
            agentsMdMaxBytes: 65536,
            envMaxBytes: 16384,
            maxInputTokens: 128000,
            pruneWindowChars: 24000,
            recoveryBand: 0.1,
            maxConsecutiveIneffective: 3,
            summaryProvider: "llm",
            summaryModel: "gpt-4o-mini",
            summaryTimeoutMs: 30000,
        },
        ...MODEL_PROFILE_VALUES,
        ...MODEL_TEMPLATE_VALUES,
    },
    embedding: {
        // 通用配置面板（ConfigLayerPanels）字段名；dotted profile 键给 ProviderHub/解析链用。
        model: "text-embedding-3-small",
        dimensions: 768,
        "profile.providerId": "openai",
        "profile.connectionKey": "conn-embed-primary",
        "profile.model": "text-embedding-3-small",
    },
    "job-policy": {
        defaultTimeoutSecs: 3600,
        maxTimeoutSecs: 86400,
    },
    logging: {
        logLevel: "INFO",
        levelAgent: "INFO",
        levelCp: "WARN",
        levelRuntime: "INFO",
        levelUi: "ERROR",
        centralTelemetryEnabled: "true",
    },
    rag: {
        chunkSize: 512,
        chunkOverlap: 64,
        topK: 6,
        minScore: 0.35,
    },
    // 这两个域的 fixtures 必须非空（GET entries=0 会触发证据门红）；字段形状待清单登记。
    "context-templates": {
        templates: [
            {
                id: "default",
                name: "默认上下文模板",
                description: "工作区默认对话上下文装配（会话历史 + 文件摘要 + 记忆片段）",
                maxTokens: 32000,
            },
        ],
        defaultTemplate: "default",
        userDefault: "default",
        providerModelDefaults: {},
    },
    pricing: {
        models: {
            "anthropic/claude-sonnet-4-5": {
                inputPerMillion: 3,
                outputPerMillion: 15,
                currency: "USD",
            },
            "openai/gpt-image-1": { imageUnit: 0.04, currency: "USD" },
        },
    },
    "user-preference": {
        memoryInjectionOptOut: false,
        theme: "dark",
        language: "zh-CN",
    },
};
