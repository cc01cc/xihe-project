import type { NodeDownloadProxyView } from "../../components/settings/useInstanceMcpRuntime";

/**
 * `GET/PUT /api/v1/instance/mcp/runtimes/node/proxy` 的响应规范化。
 *
 * <p>为什么需要：视图侧（`InstanceMcpNodeRuntimeCard`）和 composable 都按"字段必有"来写代码 ——
 * 折叠面板要 `nodeProxy.noProxy.length` / `.join()`，取数侧要 `noProxy.join(", ")`。一旦某个字段
 * 不在线上（CP 版本偏斜、灰度回滚、代理配置被清空后后端省略空数组），整页会在**渲染期**抛
 * `Cannot read properties of undefined`，而这一页是管理员的下载/安装入口，不该因为一个可选字段缺失就白屏。
 *
 * <p>规范化口径：
 * - `noProxy` / `approvedProxyKeys` 缺失或非数组 → `[]`（面板显示"无"）；
 * - `host` / `port` / `credentialId` / `selection` 等可空字段缺失 → `null`（面板显示 `—`）；
 * - `source` 缺失 → `"direct"`（中性态；解码函数 `nodeProxySourceLabel` 对未知值同样落到 direct）；
 * - `revision` 缺失 → `0`，`direct` 缺失 → `false`，`allowDirect` 缺失 → `null`（未知，不当成允许）。
 *
 * <p>规范化只补形状、不猜测语义：不认识的 `source` 原样保留，由展示层决定文案。
 */
export function normalizeNodeDownloadProxy(raw: unknown): NodeDownloadProxyView {
    const record = isRecord(raw) ? raw : {};
    return {
        source: typeof record.source === "string" ? record.source : "direct",
        selection: asNullableString(record.selection),
        proxyKey: asNullableString(record.proxyKey),
        protocol: asNullableString(record.protocol),
        host: asNullableString(record.host),
        port: typeof record.port === "number" && Number.isFinite(record.port) ? record.port : null,
        credentialId: asNullableString(record.credentialId),
        noProxy: asStringArray(record.noProxy),
        environment: asNullableString(record.environment),
        direct: record.direct === true,
        instanceDefaultSelection: asNullableString(record.instanceDefaultSelection),
        approvedProxyKeys: asStringArray(record.approvedProxyKeys),
        allowDirect: typeof record.allowDirect === "boolean" ? record.allowDirect : null,
        revision:
            typeof record.revision === "number" && Number.isFinite(record.revision)
                ? record.revision
                : 0,
        configError: asNullableString(record.configError),
    };
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null;
}

function asNullableString(value: unknown): string | null {
    return typeof value === "string" ? value : null;
}

function asStringArray(value: unknown): string[] {
    return Array.isArray(value)
        ? value.filter((item): item is string => typeof item === "string")
        : [];
}
