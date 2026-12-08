import { request, workspaceHeaders } from "../../../composables/api";
import { readActiveWorkspaceId } from "../../../lib/workspaceContext";
import {
    parseHarnessCatalogPayload,
    parseHarnessImportPayload,
    parseHarnessSessionPayload,
} from "../../../services/apiPayloadValidation";
import type { components } from "../../../types/generated/openapi";

type HarnessWire = components["schemas"];

export interface HarnessSourceOption {
    sourceKind: string;
    label: string;
    /** A configured source row exists, not merely a detection sample. */
    configured: boolean;
}

export type HarnessSourceView = Omit<HarnessWire["HarnessHistorySource"], "createdAt"> & {
    createdAt: string | null;
};

export type HarnessSessionView = Omit<
    HarnessWire["HarnessHistorySession"],
    "sourceKind" | "sourceSessionId" | "visibility" | "ownerPrincipalId"
> & {
    sourceKind: string;
    sourceSessionId: string;
    visibility: NonNullable<HarnessWire["HarnessHistorySession"]["visibility"]>;
    ownerPrincipalId: string;
};

export type HarnessDetectionView = Omit<
    HarnessWire["HarnessHistoryDetection"],
    "sourceSessionId" | "sourceKind" | "status"
> & {
    sourceSessionId: string;
    sourceKind: string;
    status: string;
};

export type HarnessCatalogView = {
    generatedAt: string;
    sources: HarnessSourceView[];
    sessions: HarnessSessionView[];
    detections: HarnessDetectionView[];
    stats: HarnessWire["HarnessHistoryStats"];
};

export type HarnessAttachmentView = HarnessWire["HarnessHistoryAttachment"];

export type HarnessEventView = Omit<HarnessWire["HarnessHistoryEvent"], "attachments"> & {
    attachments: HarnessAttachmentView[];
};

export type HarnessDshDetail = HarnessWire["HarnessHistoryDshDetail"];
export type HarnessDshEventRef = HarnessWire["HarnessHistoryDshEventRef"];

export type HarnessSessionDetailView = {
    session: HarnessSessionView;
    events: HarnessEventView[];
    dsh: HarnessDshDetail | null;
    dshUnavailableReason: HarnessWire["HarnessHistorySessionDetail"]["dshUnavailableReason"];
};

export type HarnessImportOutcome = HarnessWire["HarnessImportSessionOutcome"];

export type HarnessImportIssue = HarnessWire["HarnessImportIssue"];

export type HarnessImportReport = Omit<
    HarnessWire["HarnessImportReport"],
    "outcomes" | "issues"
> & {
    outcomes: HarnessImportOutcome[];
    issues: HarnessImportIssue[];
};

export interface BrowseParams {
    sourceKind?: string;
    project?: string;
    role?: string;
    from?: string;
    to?: string;
    q?: string;
    limit?: number;
}

function scopedHeaders(): Record<string, string> | undefined {
    const workspaceId = readActiveWorkspaceId();
    return workspaceId ? workspaceHeaders(workspaceId) : undefined;
}

function queryString(params: Record<string, string | number | undefined>): string {
    const search = new URLSearchParams();
    for (const [key, value] of Object.entries(params)) {
        if (value !== undefined && value !== "") search.set(key, String(value));
    }
    const encoded = search.toString();
    return encoded ? `?${encoded}` : "";
}

export async function browseHarnessHistory(params: BrowseParams = {}): Promise<HarnessCatalogView> {
    const raw = await request<unknown>(
        `/harness/history${queryString({
            sourceKind: params.sourceKind,
            project: params.project,
            role: params.role,
            from: params.from,
            to: params.to,
            q: params.q,
            limit: params.limit,
        })}`,
        { headers: scopedHeaders() },
    );
    return parseHarnessCatalogPayload(raw);
}

export async function readHarnessSession(
    sessionId: string,
    includeDsh = true,
): Promise<HarnessSessionDetailView> {
    const raw = await request<unknown>(
        `/harness/history/sessions/${encodeURIComponent(sessionId)}${queryString({
            includeDsh: includeDsh ? "true" : "false",
        })}`,
        { headers: scopedHeaders() },
    );
    return parseHarnessSessionPayload(raw);
}

export async function runHarnessImport(
    sourceKind: string | undefined,
    dryRun: boolean,
): Promise<HarnessImportReport> {
    const query = queryString({
        sourceKind,
        dryRun: dryRun ? "true" : "false",
    });
    const raw = await request<unknown>(`/harness/imports${query}`, {
        method: "POST",
        headers: scopedHeaders(),
    });
    return parseHarnessImportPayload(raw);
}
