export type ReadMode = "lines" | "paragraphs" | "skip_empty" | "sampled" | "search";

export interface NotebookStats {
    lines: number;
    nonEmptyLines: number;
    paragraphs: number;
    codePoints: number;
    utf8Bytes: number;
}

export interface NotebookMetadata {
    id: string | null;
    ownerPrincipalType: "user" | "agent_principal";
    ownerPrincipalId: string;
    homeScope: "instance";
    revision: number;
    ttlDays: number;
    expiresAt: string | null;
    deletedAt: string | null;
    createdAt: string | null;
    updatedAt: string | null;
    stats: NotebookStats;
    readable: boolean;
}

export interface NotebookExport extends NotebookMetadata {
    bodyMarkdown: string;
    source: string;
}

export interface ReadWindow {
    revision: number;
    ttlDays: number;
    expiresAt: string | null;
    stats: NotebookStats;
    readable: boolean;
    metadata?: NotebookMetadata;
    text?: string;
    fromLine?: number;
    toLine?: number;
    fromParagraph?: number;
    toParagraph?: number;
    truncated: boolean;
    sampled: boolean;
    mode: ReadMode;
    cursor: { revision: number; nextLine: number; nextParagraph?: number };
    hits?: Array<{ line: number; text: string }>;
}

export function readPath(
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
    return `/scratchpad/notebook/read?${params}`;
}

export function nextPath(
    window: ReadWindow,
    options: { query?: string; everyN?: number } = {},
): string {
    const params = new URLSearchParams({
        mode: window.mode,
        cursorRevision: String(window.cursor.revision),
    });
    if (window.mode === "paragraphs") {
        params.set("fromParagraph", String(window.cursor.nextParagraph ?? 1));
    } else {
        params.set("fromLine", String(window.cursor.nextLine));
    }
    if (window.mode === "sampled") params.set("everyN", String(Math.max(2, options.everyN ?? 2)));
    if (window.mode === "search") params.set("query", (options.query ?? "").trim());
    return `/scratchpad/notebook/read?${params}`;
}
