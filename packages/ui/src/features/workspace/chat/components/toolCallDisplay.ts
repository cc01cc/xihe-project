import type { Diagnostic } from "../../../../types";

export function formatDiagnosticLocation(item: Diagnostic): string {
    if (!item.file) return "";
    if (item.line === null) return item.file;
    if (item.column === null) return `${item.file}:${item.line}`;
    return `${item.file}:${item.line}:${item.column}`;
}

export function diagnosticSeverityClass(severity: Diagnostic["severity"]): string {
    return severity === "error" ? "text-destructive" : "text-muted-foreground";
}

export function diagnosticRowKey(item: Diagnostic, index: number): string {
    return `${item.file ?? ""}:${item.line ?? ""}:${item.column ?? ""}:${index}`;
}

/** 折叠行摘要：参数里最能说明「这次调用在干什么」的字段，否则退回原文首行。 */
export function toolArgumentsSummary(rawValue: unknown): string {
    const raw = typeof rawValue === "string" ? rawValue : "";
    if (!raw) return "";
    try {
        const parsed = JSON.parse(raw) as Record<string, unknown>;
        const keys = ["command", "path", "prompt", "query", "url", "pattern", "file", "model"];
        for (const key of keys) {
            const value = parsed[key];
            if (typeof value === "string" && value.trim()) {
                return value.trim().split("\n")[0]!.slice(0, 60);
            }
        }
        const firstString = Object.values(parsed).find(
            (value): value is string => typeof value === "string" && Boolean(value.trim()),
        );
        if (firstString) return firstString.trim().split("\n")[0]!.slice(0, 60);
    } catch {
        // 参数不是 JSON（旧快照/截断）：退回原文首行。
    }
    return raw.trim().split("\n")[0]!.slice(0, 60);
}
