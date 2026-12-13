/**
 * 配置读面与 SSE：用户事件 / 遥测 / embedding / Provider 目录 / 模型 / 输入类型。
 */
import { type MockRouteContext, parseEmbeddingProfile, mergedEntries } from "./api-server-support";

// 会话/消息/投影夹具（长值样本供聊天面折行取证）。

// team-board 真挂载读数夹具（真栈无写端点 ⇒ 只能在预览车道造非空投影）。

// 工作区智能体夹具 —— capSource 四态 + 记忆/角色绑定 + 写面判定。

// 个人主体列表夹具（行内「配置」入口 + 详情抽屉的唯一数据源）。

// 工作区成员面夹具 + dispatch（没有它成员页报 API error 404）。

// 角色页的原子目录 —— 从 CP policy 源码派生（43 = 40 action + 3 capability），
// 不抄第二份清单；派生与边界见 data/roleCatalog.ts 文件头。

import {
    handleProviderConnectionResource,
    mockModelCatalogResponse,
} from "./data/providerConnections";

// 工作区**自动化任务**与**仓库状态**两条读面 —— 缺它们时页面是
// 「请求失败」红条 / 文件树面板常驻「加载失败」。夹具与出处见 data/scheduledTasks.ts 文件头。

export function handleConfigReadRoutes(ctx: MockRouteContext): boolean | void {
    const { path, req, res, respond, url, log } = ctx;
    if (path === "/user-events") {
        // 最小 SSE stub：首帧 event: connected 后保持连接。**不能回 404** ——
        // 客户端的 fetch-event-source 对 404 会进无限退避重连，把日志刷满。
        res.statusCode = 200;
        res.setHeader("content-type", "text/event-stream; charset=utf-8");
        res.setHeader("cache-control", "no-cache, no-transform");
        res.setHeader("connection", "keep-alive");
        res.setHeader("x-accel-buffering", "no");
        res.write(": mock lane user-events stub\n\n");
        res.write("event: connected\ndata: {}\n\n");
        const heartbeat = setInterval(() => {
            try {
                res.write(": ping\n\n");
            } catch {
                // 客户端已经断开：由下面的 close 清理，这里不需要额外动作。
            }
        }, 15000);
        req.on("close", () => {
            clearInterval(heartbeat);
            res.end();
        });
        log?.("[mock-api] SSE /user-events → connected（stub 保活）");
        return true;
    }
    if (path === "/telemetry/logs" && (req.method ?? "GET") === "POST") {
        // 空实现：不落盘、不转发，只把 body 读完回 200，避免请求挂着。
        req.on("data", () => {});
        req.on("end", () => respond(200, { status: "ok" }));
        return true;
    }

    // embedding 面板（EmbeddingSettingsPanel）依赖的 3 个契约端点：
    // 有效 profile 解析 / 连接测试 / （写路径复用 PUT /config/instance/embedding）。
    if (path === "/config/embedding/effective") {
        // 由「写入后的层数据」解析，不返回静态 fixture —— 否则 PUT 成功后
        // 页面仍显示旧 profile（PUT 后 effective 也要读到新值）。
        const instanceProfile = parseEmbeddingProfile(mergedEntries("instance", "embedding"));
        const userProfile = parseEmbeddingProfile(mergedEntries("user", "embedding"));
        const profile = userProfile ?? instanceProfile;
        const profileScope = userProfile ? "user" : instanceProfile ? "instance" : null;
        const contract = { modelId: "text-embedding-3-small", dimension: 768 };
        if (!profile || !profileScope) {
            return respond(200, {
                profile: null,
                profileScope: null,
                resolved: null,
                contract,
                code: "EMBEDDING_PROFILE_UNSET",
            });
        }
        return respond(200, {
            profile,
            profileScope,
            resolved: {
                providerId: profile.providerId,
                connectionKey: profile.connectionKey,
                providerConnectionId: profile.connectionKey,
                connectionOwnerScope: "instance",
                connectionRevision: 1,
                modelId: profile.model,
                dimension: contract.dimension,
                profileScope,
                modelSource: "pinned-contract",
            },
            contract,
        });
    }
    if (path === "/config/embedding/test" && (req.method ?? "GET") === "POST") {
        return respond(200, {
            status: "ok",
            model: "text-embedding-3-small",
            dimension: 768,
            requestId: "mock-embed-test-1",
        });
    }

    // Provider 面（model-config 页 = ProviderHub）：目录 / 连接 / 模型目录 / 输入类型。
    /**
     * mock 前置（判据②a）：`defaultApiType` 与
     * `supportedApiTypes` 是 `ProviderDefinition.required` 八项里的两项（`openapi.yaml:8069`），
     * 而 `ProviderHub:710` 读 `provider.defaultApiType.apiTypeId`、`:716` 读
     * `supportedApiTypes.find(...)` ⇒ 缺任一项，点「连接」选 provider 后 `resetForm` 当场抛
     * `Cannot read properties of undefined (reading 'apiTypeId')`，表单永不出现
     * ⇒ **mock 车道的「新建连接」入口不可用**（按钮渲染了但一点就抛）。
     *
     * 目录**逐字镜像 CP 真源**，不用 mock 近似值。
     * 真源 = `packages/control-plane/src/main/resources/provider-catalog/providers.json`
     * （openai `:2-15`、anthropic `:16-29`、dashscope-qwen `:100-122`）。据此纠正 284 那批的
     * 近似：`adapter` openai 是 **native-litellm**（不是 openai-compatible）、`modelDiscovery`
     * 是 **remote-models**（不是 curated）、chat 型 `capability.vision` 是 **false**（不是 true）、
     * `credential.placeholder` 用 CP 原文、`supports` 补 `toolsPartial`/`visionPartial`。
     *
     * **为什么加第三个 provider**：CP `ProviderConnectionService.create:213` 调
     * `catalog.supportedPair(providerId, apiTypeId, version)` ⇒ **类型按 provider 约束**；
     * CP 里唯一支持 `dashscope-multimodal-embedding` 的是 **dashscope-qwen**（providers.json:109-118），
     * openai 只支持 openai-chat-completions（`:11`）⇒ embedding 连接挂在 openai 上是**非法组合**，
     * 只改 apiTypeId 会造出新漂移 ⇒ providerId 必须一起对齐。
     *
     * **诚实边界（仍是 mock，不是 CP）**：① 这里只搬 CP 23 个 provider 里的 **3 个**、5 个 API Type
     * 里的 **3 个** —— 是**子集**，不是另一套词表；② `catalogRevision: "v3"` 表示夹具带了
     * per-API-Type tools+vision capability（契约 `:8065` 的 v3 语义），**不代表 mock 实现了 v3 全部行为**；
     * ③ 连接的写面仍不复刻 key 唯一性 / revision CAS / 真 verify（见 data/providerConnections.ts）。
     */
    if (path === "/provider-catalog") {
        return respond(200, {
            catalogRevision: "v3",
            providers: [
                {
                    id: "openai",
                    displayName: "OpenAI",
                    category: "recommended",
                    description: "GPT 系列模型，支持流式与工具调用。",
                    adapter: "native-litellm",
                    litellmProvider: "openai",
                    defaultBaseUrl: "https://api.openai.com/v1",
                    modelDiscovery: "remote-models",
                    supportedApiTypes: [
                        {
                            apiTypeId: "openai-chat-completions",
                            version: 1,
                            capability: { tools: true, vision: false },
                        },
                    ],
                    defaultApiType: {
                        apiTypeId: "openai-chat-completions",
                        version: 1,
                    },
                    credential: {
                        type: "api-key",
                        required: true,
                        placeholder: "sk-...",
                    },
                    supports: {
                        customBaseUrl: true,
                        streaming: true,
                        tools: true,
                        vision: true,
                        toolsPartial: false,
                        visionPartial: false,
                    },
                },
                {
                    id: "anthropic",
                    displayName: "Anthropic",
                    category: "recommended",
                    description: "Claude 系列模型，支持流式与工具调用。",
                    adapter: "native-litellm",
                    litellmProvider: "anthropic",
                    defaultBaseUrl: "https://api.anthropic.com/v1",
                    modelDiscovery: "remote-models",
                    supportedApiTypes: [
                        {
                            apiTypeId: "anthropic-messages",
                            version: 1,
                            capability: { tools: true, vision: false },
                        },
                    ],
                    defaultApiType: { apiTypeId: "anthropic-messages", version: 1 },
                    credential: {
                        type: "api-key",
                        required: true,
                        placeholder: "sk-ant-...",
                    },
                    supports: {
                        customBaseUrl: true,
                        streaming: true,
                        tools: true,
                        vision: true,
                        toolsPartial: false,
                        visionPartial: false,
                    },
                },
                {
                    id: "dashscope-qwen",
                    displayName: "通义千问 Qwen",
                    category: "recommended",
                    description: "阿里云百炼 Qwen 系列，兼容模式接入。",
                    adapter: "native-litellm",
                    litellmProvider: "dashscope",
                    defaultBaseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    modelDiscovery: "remote-models",
                    supportedApiTypes: [
                        {
                            apiTypeId: "openai-chat-completions",
                            version: 1,
                            capability: { tools: true, vision: true },
                        },
                        {
                            apiTypeId: "dashscope-multimodal-embedding",
                            version: 1,
                            defaultBaseUrl: "https://dashscope.aliyuncs.com/api/v1",
                            modelDiscovery: "manual",
                            capability: { tools: false, vision: false },
                        },
                    ],
                    defaultApiType: {
                        apiTypeId: "openai-chat-completions",
                        version: 1,
                    },
                    credential: {
                        type: "api-key",
                        required: true,
                        placeholder: "sk-...",
                    },
                    supports: {
                        customBaseUrl: true,
                        streaming: true,
                        tools: true,
                        vision: true,
                        toolsPartial: true,
                        visionPartial: true,
                    },
                },
            ],
        });
    }
    /**
     * 写面必须按方法分支：**无方法守卫**的静态列表会让 POST 也回 200 + 原样三行
     * （假保存：UI 弹「已保存」而列表不变，验「能建连接」必假绿），且 scope 必须大写
     * `INSTANCE`（CP 枚举与 `ProviderScope` 都是大写；小写全被渲染成「User」徽标）。
     * 夹具与写面都在 `data/providerConnections.ts`，这里只做一次 dispatch
     * （与工作区智能体同形）。未知 suffix 仍 404 `MOCK_ENDPOINT_MISSING`。
     */
    if (/^\/provider-connections(\/|$)/.test(path)) {
        const connMethod = req.method ?? "GET";
        const readConnBody = (): Promise<Record<string, unknown>> =>
            new Promise((resolveBody) => {
                let raw = "";
                req.on("data", (chunk: unknown) => {
                    raw += String(chunk);
                });
                req.on("end", () => {
                    try {
                        resolveBody(raw ? (JSON.parse(raw) as Record<string, unknown>) : {});
                    } catch {
                        resolveBody({});
                    }
                });
            });
        void handleProviderConnectionResource({
            method: connMethod,
            path,
            url,
            readJsonBody: readConnBody,
        })
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        type: "about:blank",
                        title: "Not Found",
                        status: 404,
                        code: "MOCK_ENDPOINT_MISSING",
                        requestId: "mock-request",
                    });
                }
                log?.(`[mock-api] ${connMethod} ${path} → ${result.status}`);
                return result.status === 204
                    ? respond(204, null)
                    : respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${connMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }
    if (path === "/models") {
        // 目录与连接夹具同源（key = connectionId，条目带 connectionId），
        // 新建连接的手填模型走 verify 回显，不在这里另造一份名字。
        return respond(200, mockModelCatalogResponse());
    }
    /**
     * API Type 注册表同样**逐字镜像 CP**
     * （`control-plane/src/main/resources/api-input-types/api-input-types.json`）。
     * 名字必须是 CP 真名（如 **openai-chat-completions**，不是简写 `openai-chat`），
     * `path`/`requestShape`/`responseShape`/`streamShape` 也照 CP 抄，不写简写
     * （CP 的 path 不含 `/v1` 前缀，前缀由 **requiredBaseSuffix** 承载）。
     * `requiredBaseSuffix` 是契约 **required** 字段（`openapi.yaml:8050/:8057`），
     * 不能漏（UI `types/providerConnection.ts:51-60 ApiInputType` 当前也没有）。
     * 只搬夹具用得到的 3 型（CP 共 5 型）：**子集，不是另一套词表**。
     */
    if (path === "/api-input-types") {
        return respond(200, {
            types: [
                {
                    apiTypeId: "openai-chat-completions",
                    version: 1,
                    operation: "chat",
                    method: "POST",
                    path: "/chat/completions",
                    requiredBaseSuffix: "/v1",
                    requestShape: "messages, model, stream, tools, temperature, max_tokens",
                    responseShape: "choices, usage",
                    streamShape: "chat.completion.chunk",
                },
                {
                    apiTypeId: "anthropic-messages",
                    version: 1,
                    operation: "chat",
                    method: "POST",
                    path: "/messages",
                    requiredBaseSuffix: "/v1",
                    requestShape: "messages, model, stream, tools, max_tokens",
                    responseShape: "content, usage",
                    streamShape: "message.delta",
                },
                {
                    apiTypeId: "dashscope-multimodal-embedding",
                    version: 1,
                    operation: "embedding",
                    method: "POST",
                    path: "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding",
                    requiredBaseSuffix: "/api/v1",
                    requestShape: "model, input.contents, parameters.dimension",
                    responseShape: "output.embeddings, usage, requestId",
                    streamShape: "none",
                },
            ],
        });
    }
    return;
}
