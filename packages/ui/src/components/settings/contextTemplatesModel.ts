import type { ApiRequestTemplate } from "../../services/apiRequestTemplates";

export const CONTEXT_TEMPLATE_PALETTE = [
    "user_input",
    "agent_instructions",
    "skill_catalog",
    "agent_memory",
    "model",
    "conversation_history",
    "tools",
    "rag_context",
] as const;

export const TEMPLATE_STATUS_LABEL_KEYS: Record<string, string> = {
    draft: "settings.apiRequest.statusDraft",
    published: "settings.apiRequest.statusPublished",
};

export function templateStatusLabel(
    status: string | null | undefined,
    t: (key: string) => string,
): string {
    if (!status) return "—";
    const key = TEMPLATE_STATUS_LABEL_KEYS[status];
    return key ? t(key) : status;
}

/** 正文的格式无关形态：能解析就按 JSON 值比较，否则退回原文。 */
export function canonicalTemplateBody(text: string | undefined): string {
    if (!text) return "";
    try {
        return JSON.stringify(JSON.parse(text));
    } catch {
        return text;
    }
}

export function templateSignature(item: ApiRequestTemplate | null): string {
    if (!item) return "";
    return JSON.stringify([
        item.id,
        item.version,
        item.name,
        item.description,
        item.apiTypeId,
        item.apiTypeVersion,
        canonicalTemplateBody(item.bodySource),
        item.status,
    ]);
}

export function nextTemplateRevision(
    selected: ApiRequestTemplate | null,
    templates: ApiRequestTemplate[],
    status: ApiRequestTemplate["status"],
): ApiRequestTemplate | null {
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
