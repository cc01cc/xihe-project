import { request } from "../composables/api";
import { logger } from "../lib/logger";
import { parseConfigWithMetaPayload } from "./apiPayloadValidation";

export interface TemplateRef {
    // task-253：工作区层移除后，模板引用只可能在实例/用户两层。
    layer: "instance" | "user";
    templateId: string;
    version: number;
}
export interface ApiRequestTemplate {
    id: string;
    version: number;
    name: string;
    description?: string;
    apiTypeId: string;
    apiTypeVersion: number;
    bodySource: string;
    status: "draft" | "published";
}
export interface TemplateOption extends TemplateRef {
    name: string;
    apiTypeId: string;
    apiTypeVersion: number;
}
export interface TemplateDiagnostic {
    code: string;
    path: string;
    message: string;
}
export function parseTemplates(raw?: string): ApiRequestTemplate[] {
    if (!raw) return [];
    try {
        const value: unknown = JSON.parse(raw);
        return Array.isArray(value) ? (value as ApiRequestTemplate[]) : [];
    } catch (cause) {
        logger.warn("Invalid API request template configuration", cause);
        return [];
    }
}
/**
 * 模板引用的稳定键。`layer` 放宽为 string：会话记录（CP `Session.contextTemplateLayer`）
 * 仍可能报历史 workspace 层（契约侧只标 deprecated、未删枚举），UI 不再新增该层绑定，
 * 但读回时必须能如实展示，键也就不该把类型收窄回两层。
 */
export function templateKey(ref: { layer: string; templateId: string; version: number }): string {
    return `${ref.layer}:${ref.templateId}:${ref.version}`;
}
/**
 * DSD-1508 ③：模板选项标签 = 「name + v{version}」。模板名本身常自带版本后缀
 * （真栈实例 `openai-chat-completions default v2` 再拼 v2 ⇒「… default v2 v2」），
 * 所以末尾已是 `vN` 时按 version 对齐：相等原样返回，不等把旧后缀换成当前版本，
 * 任何情况下都不会出现两个版本号。名称里的其它数字（如 `gpt-4`）不受影响。
 */
const VERSION_SUFFIX = /(?:^|[\s_\-/])v(\d+)$/i;
export function templateLabel(name: string, version: number): string {
    const base = name.trim();
    const matched = VERSION_SUFFIX.exec(base);
    if (!matched) return `${base} v${version}`;
    if (Number(matched[1]) === version) return base;
    return `${base.slice(0, matched.index).trimEnd()} v${version}`;
}
export function validateTemplate(template: ApiRequestTemplate) {
    return request<{ valid: boolean; diagnostics: TemplateDiagnostic[] }>(
        `/api-input-types/${encodeURIComponent(template.apiTypeId)}/versions/${template.apiTypeVersion}/validate`,
        { method: "POST", body: JSON.stringify({ bodySource: template.bodySource }) },
    );
}

/**
 * task-1206：试发入参。`dryRun` 复用既有校验路由（不新增公开路径），
 * CP 只做鉴权、发租约、频控与记录，真实外发交给 Agent。
 */
export interface TemplateProbeInput {
    apiTypeId: string;
    apiTypeVersion: number;
    bodySource: string;
    connectionId: string;
    model: string;
}
/**
 * 回显四件事：原始 HTTP status、响应前 200 字节、耗时、错误码。
 *
 * `httpStatus` 是供应商的原始状态，不做归类：供应商会把 404 包在 400 里
 * （实测 `param: "404 NOT_FOUND"`），只按 status 映射文案会误判。
 * `transportError` 只在根本没有拿到响应时出现（超时 / 代理重置等）。
 */
export interface TemplateProbeResult {
    outcome: "ok" | "failed";
    httpStatus: number | null;
    first200: string;
    elapsedMs: number;
    errorCode: string | null;
    providerDetail?: string | null;
    transportError?: string | null;
    requestId?: string;
}
export function probeTemplate(input: TemplateProbeInput) {
    return request<TemplateProbeResult>(
        `/api-input-types/${encodeURIComponent(input.apiTypeId)}/versions/${input.apiTypeVersion}/validate`,
        {
            method: "POST",
            body: JSON.stringify({
                bodySource: input.bodySource,
                dryRun: "true",
                connectionId: input.connectionId,
                model: input.model,
            }),
        },
    );
}
export async function readTemplateConfig(layer: TemplateRef["layer"]) {
    const query = new URLSearchParams({ layer, includeMeta: "true" });
    const raw = await request<unknown>(`/config/model-config?${query}`);
    return parseConfigWithMetaPayload(raw).entries;
}
/** task-253：只列实例 / 用户两层（工作区层调用已从 UI 移除）。 */
export async function listVisibleTemplates(): Promise<TemplateOption[]> {
    const layers: TemplateRef["layer"][] = ["instance", "user"];
    const result = await Promise.all(
        layers.map(async (layer) => {
            const entries = await readTemplateConfig(layer);
            return parseTemplates(entries.templates)
                .filter((item) => item.status === "published")
                .map((item) => ({
                    layer,
                    templateId: item.id,
                    version: item.version,
                    name: item.name,
                    apiTypeId: item.apiTypeId,
                    apiTypeVersion: item.apiTypeVersion,
                }));
        }),
    );
    return result.flat();
}
