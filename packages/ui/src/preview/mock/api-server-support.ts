/**
 * mock API 的公共底座：能力位、内存配置层、写体平铺、`/mcp` 工具面与响应写出。
 *
 * <p>从 `api-server.ts` 抽出，让路由处理器与插件外壳共用同一份状态（内存配置层与工作区常量
 * 不能复制第二份，否则「保存后再读回」在预览车道会失真）。</p>
 */
import type { IncomingMessage, ServerResponse } from "node:http";
import { CONFIG_SCHEMA_CATALOG } from "../../lib/configSchemaCatalog";
import { MOCK_VALUES } from "./data/mockValues";
import {
    deleteNode,
    isMockFsError,
    listDirectory,
    makeDirectory,
    readFileRange,
    readFileText,
    transferNode,
    writeFile,
} from "./data/workspaceTree";

/** 单条 mock 路由拿到的请求上下文；`respond` 恒返回 true，便于 `return respond(...)` 直出。 */
export interface MockRouteContext {
    url: URL;
    path: string;
    req: IncomingMessage;
    res: ServerResponse;
    respond: (status: number, body: unknown) => boolean;
    log: ((line: string) => void) | undefined;
}

export const CAPABILITIES = {
    isInstanceAdmin: true,
    isInstanceSuper: true,
    canCreateWorkspace: true,
};

/** Isolation projection: neutral default + in-memory writes for the preview lane. */
export const mockIsolationModes = new Map<string, "scoped" | "workspace">();
export function mockIsolation(sessionId: string): "scoped" | "workspace" {
    return mockIsolationModes.get(sessionId) ?? "workspace";
}

/** mock lane 的「当前工作区」（字段对齐 ApiWorkspace，storageMode 用产品默认 direct_attach）。 */
export const MOCK_WORKSPACE = {
    id: "9f8e7d6c-5b4a-4321-8fed-cba987654321",
    name: "Xihe 主工作区",
    description: "mock lane 工作区（真实 API 形状）",
    ownerId: "mock-user",
    storageBackend: "direct",
    storageMode: "direct_attach",
    executionMode: "host",
    workspaceRole: "OWNER",
    canWrite: true,
    hostPath: null,
    // 两个声明根（多根契约的数据面；这里只填数据）。
    // path 是 workspace 相对路径、只用于组头显示（FileTreePanel.vue:161-166 优先取它）；
    // 文件树用的是 root 相对路径，与 path 无关（见 data/workspaceTree.ts 头注释）。
    roots: [
        { id: "mock-root-main", alias: "主根", position: 0, path: "mock/main" },
        { id: "mock-root-docs", alias: "文档根", position: 1, path: "mock/docs" },
    ],
    createdAt: "2026-11-01T09:00:00Z",
    updatedAt: "2026-11-11T09:00:00Z",
};

export function sendJson(res: ServerResponse, status: number, body: unknown): void {
    res.statusCode = status;
    res.setHeader("content-type", "application/json; charset=utf-8");
    res.setHeader("cache-control", "no-store");
    res.end(JSON.stringify(body));
}

/**
 * 内存持久 —— 保存走真 PUT，写到内存（不校验、不回 400），
 * 刷新页面能读回（dev server 进程活着期间有效；重启即回到 fixtures 初值）。
 */
export const layerMemory = new Map<string, Record<string, Record<string, string>>>();

export function memoryFor(layer: string, domain: string): Record<string, string> {
    const layerMap = layerMemory.get(layer) ?? {};
    layerMemory.set(layer, layerMap);
    layerMap[domain] = layerMap[domain] ?? {};
    return layerMap[domain];
}

export function mergedEntries(layer: string, domain: string): Record<string, string> {
    const base = layer === "instance" ? entriesFor(domain) : {};
    return { ...base, ...memoryFor(layer, domain) };
}

/** 写路径 body → CP 的 string map：嵌套对象展开成点号键（含 profile:{...}）。 */
export function flattenWrite(
    source: Record<string, unknown>,
    prefix = "",
    out: Record<string, string> = {},
): Record<string, string> {
    for (const [rawKey, value] of Object.entries(source)) {
        const key = prefix ? `${prefix}.${rawKey}` : rawKey;
        if (value !== null && typeof value === "object" && !Array.isArray(value)) {
            flattenWrite(value as Record<string, unknown>, key, out);
            continue;
        }
        out[key] =
            value === null || value === undefined
                ? ""
                : typeof value === "string"
                  ? value
                  : JSON.stringify(value);
    }
    return out;
}

export interface MockEmbeddingProfile {
    providerId: string;
    connectionKey: string;
    model: string;
}

/** 读回 profile：优先 profile（JSON 字符串），退化到点号键（fixtures 形状）。 */
export function parseEmbeddingProfile(
    entries: Record<string, string>,
): MockEmbeddingProfile | null {
    const raw = entries.profile;
    if (raw) {
        try {
            const parsed = JSON.parse(raw) as Partial<MockEmbeddingProfile>;
            if (parsed?.providerId && parsed?.connectionKey && parsed?.model) {
                return parsed as MockEmbeddingProfile;
            }
        } catch {
            // 不是 JSON 就落回点号键；不是错误，不需要日志噪音。
        }
    }
    const providerId = entries["profile.providerId"];
    const connectionKey = entries["profile.connectionKey"];
    const model = entries["profile.model"];
    if (providerId && connectionKey && model) return { providerId, connectionKey, model };
    return null;
}

/** 把 schema 字段的 mock 值拍平成 CP `GET /config/{domain}` 的 string map。 */
export function entriesFor(domain: string): Record<string, string> {
    const fields = CONFIG_SCHEMA_CATALOG[domain] ?? [];
    const values = MOCK_VALUES[domain] ?? {};
    const entries: Record<string, string> = {};
    const hasAggregate = (key: string): boolean => {
        const dot = key.indexOf(".");
        return dot > 0 && key.slice(0, dot) in values;
    };
    for (const field of fields) {
        // 面板按聚合键取值（defaults / models 整块 JSON）时，dotted 展开键不再单独下发，
        // 否则「本域 N 项配置」会比真实现多算 N 行。
        if (hasAggregate(field.key)) continue;
        const value = values[field.key];
        if (value === undefined) continue;
        entries[field.key] = typeof value === "string" ? value : JSON.stringify(value);
    }
    // schema 与「产品面板字段」不完全同名（例：model-config 的 schema 是 dotted 键
    // defaults.softThresholdPct，面板要的是整块 defaults/models JSON）⇒ fixtures 里多出来的
    // 键也要下发，否则面板取不到值只会渲染空编辑器。
    const catalogKeys = new Set(fields.map((field) => field.key));
    for (const [key, value] of Object.entries(values)) {
        if (key in entries || catalogKeys.has(key)) continue;
        entries[key] = typeof value === "string" ? value : JSON.stringify(value);
    }
    return entries;
}

export type MockToolOutcome =
    | { ok: true; structured?: unknown; text?: string }
    | { ok: false; code: string; detail?: string };

/**
 * `/mcp` 的工具面 —— 只覆盖 UI 真会调的那 8 个工具
 * （`composables/api.ts:4354-4437` 全量枚举：list_directory / read_file / read_file_range /
 * write_file / delete_file / move_file / copy_file / mkdir）。
 *
 * 未列出的工具回 `UNKNOWN_TOOL`（对应契约 400 UNKNOWN_TOOL 语义），**不静默成功** ——
 * 静默成功会让「工具其实没实现」在 UI 上表现成一切正常。
 */
export function callMockTool(name: string, args: Record<string, unknown>): MockToolOutcome {
    const rootId = typeof args.rootId === "string" ? args.rootId : undefined;
    const path = typeof args.path === "string" ? args.path : "";
    const numberArg = (value: unknown): number | undefined =>
        typeof value === "number" && Number.isFinite(value) ? value : undefined;
    switch (name) {
        case "list_directory": {
            const result = listDirectory(rootId, path);
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, structured: result };
        }
        case "read_file": {
            const result = readFileText(rootId, path);
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, text: result.content };
        }
        case "read_file_range": {
            const result = readFileRange(
                rootId,
                path,
                numberArg(args.offset),
                numberArg(args.limit),
            );
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, structured: result };
        }
        case "write_file": {
            const result = writeFile(
                rootId,
                path,
                typeof args.content === "string" ? args.content : "",
            );
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, text: result.message };
        }
        case "mkdir": {
            const result = makeDirectory(rootId, path);
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, text: result.message };
        }
        case "delete_file": {
            const result = deleteNode(rootId, path);
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, text: result.message };
        }
        case "move_file":
        case "copy_file": {
            const from = typeof args.from === "string" ? args.from : "";
            const to = typeof args.to === "string" ? args.to : "";
            const result = transferNode(rootId, from, to, name === "copy_file");
            return isMockFsError(result)
                ? { ok: false, ...result }
                : { ok: true, text: result.message };
        }
        default:
            return { ok: false, code: "UNKNOWN_TOOL", detail: name };
    }
}
