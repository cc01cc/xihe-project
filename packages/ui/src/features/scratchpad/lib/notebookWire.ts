export type ReadMode = "lines" | "paragraphs" | "skip_empty" | "sampled" | "search";

export interface NotebookStats {
    lines: number;
    nonEmptyLines: number;
    paragraphs: number;
    codePoints: number;
    utf8Bytes: number;
}

export interface NotebookMetadata {
    id: string;
    containerId: string;
    title: string;
    ownerPrincipalType: "user" | "agent_principal";
    ownerPrincipalId: string;
    homeScope: "instance";
    revision: number;
    ttlDays: number;
    expiresAt: string;
    archivedAt: string | null;
    createdAt: string;
    updatedAt: string;
    stats: NotebookStats;
    readable: boolean;
}

export interface NotebookExport extends NotebookMetadata {
    bodyMarkdown: string;
    source: string;
}

export interface NotebookList {
    containerId: string | null;
    ownerPrincipalType: "user" | "agent_principal" | null;
    ownerPrincipalId: string | null;
    homeScope: "instance";
    notebooks: NotebookMetadata[];
}

export function notebookPath(notebookId: string): string {
    return `/scratchpad/notebooks/${encodeURIComponent(notebookId)}`;
}

export function readPath(
    notebookId: string,
    mode: ReadMode,
    options: { query?: string; everyN?: number } = {},
): string {
    const params = new URLSearchParams({ mode, fromLine: "1" });
    if (mode === "paragraphs") {
        params.delete("fromLine");
        params.set("fromParagraph", "1");
    }
    if (mode === "sampled") params.set("everyN", String(Math.max(2, options.everyN ?? 2)));
    if (mode === "search") params.set("query", (options.query ?? "").trim());
    return `${notebookPath(notebookId)}/read?${params}`;
}
