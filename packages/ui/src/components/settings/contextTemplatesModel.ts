import type { ApiRequestTemplate } from "../../services/apiRequestTemplates";

/** A request-template revision also carries the context components (task-2199 / WUI-018). */
export type RequestTemplate = ApiRequestTemplate & { components?: unknown[] };

/** 正文的格式无关形态：能解析就按 JSON 值比较，否则退回原文。 */
export function canonicalTemplateBody(text: string | undefined): string {
    if (!text) return "";
    try {
        return JSON.stringify(JSON.parse(text));
    } catch {
        return text;
    }
}

export function templateSignature(item: RequestTemplate | null): string {
    if (!item) return "";
    return JSON.stringify([
        item.id,
        item.version,
        item.name,
        item.description,
        item.apiTypeId,
        item.apiTypeVersion,
        canonicalTemplateBody(item.bodySource),
        JSON.stringify(item.components ?? null),
        item.status,
    ]);
}

export function nextTemplateRevision(
    selected: RequestTemplate | null,
    templates: RequestTemplate[],
    status: ApiRequestTemplate["status"],
): RequestTemplate | null {
    if (!selected) return null;
    const persisted = templates.find(
        (item) => item.id === selected.id && item.version === selected.version,
    );
    const max = Math.max(
        0,
        ...templates.filter((item) => item.id === selected.id).map((item) => item.version),
    );
    return {
        ...selected,
        status,
        version: persisted?.status === "published" ? max + 1 : selected.version,
    };
}
