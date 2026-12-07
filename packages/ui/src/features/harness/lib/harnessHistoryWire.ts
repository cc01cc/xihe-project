import { request, workspaceHeaders } from "../../../composables/api";
import { readActiveWorkspaceId } from "../../../lib/workspaceContext";

export interface HarnessSourceView {
    id: string;
    sourceKind: string;
    sourceId: string;
    label: string;
    formatFamily: string | null;
    formatVersion: number | null;
    adapterVersion: string | null;
    detectionConfidence: string | null;
    detectionEvidence: string | null;
    unverified: boolean;
    createdAt: string | null;
    lastImportAt: string | null;
}

export interface HarnessSourceOption {
    sourceKind: string;
    label: string;
}

export interface HarnessSessionView {
    sessionId: string;
    sourceKind: string;
    sourceId: string | null;
    sourceLabel: string | null;
    sourceSessionId: string;
    title: string | null;
    cwdLabel: string | null;
    startedAt: string | null;
    endedAt: string | null;
    visibility: string;
    ownerPrincipalId: string;
    lastImportedAt: string | null;
    formatFamily: string | null;
    formatVersion: number | null;
    adapterVersion: string | null;
    normalizedSchemaVersion: string | null;
    completeness: string | null;
    projectionDomain: string | null;
    detectionConfidence: string | null;
    detectionEvidence: string | null;
    metadataOnly: boolean;
    unverified: boolean;
}

export interface HarnessDetectionView {
    sourceSessionId: string;
    sourceKind: string;
    status: string;
    completeness: string | null;
    formatFamily: string | null;
    formatVersion: number | null;
    adapterVersion: string | null;
    normalizedSchemaVersion: string | null;
    projectionDomain: string | null;
    detectionConfidence: string | null;
    detectionEvidence: string | null;
    errorCode: string | null;
    errorDetail: string | null;
    eventCount: number;
    chunkCount: number;
    attachmentCount: number;
    metadataOnly: boolean;
    unverified: boolean;
    startedAt: string | null;
    finishedAt: string | null;
}

export interface HarnessCatalogView {
    generatedAt: string;
    sources: HarnessSourceView[];
    sessions: HarnessSessionView[];
    detections: HarnessDetectionView[];
    stats: {
        sourceCount: number;
        sessionCount: number;
        detectionCount: number;
        metadataOnlyCount: number;
        unverifiedCount: number;
    };
}

export interface HarnessAttachmentView {
    linkId: string;
    fileId: string | null;
    status: string;
    sourceKind: string;
    sourceRef: string;
    originalName: string | null;
    mimeType: string | null;
    sizeBytes: number;
    href: string | null;
}

export interface HarnessEventView {
    eventId: string;
    sequence: number;
    role: string | null;
    eventType: string | null;
    toolName: string | null;
    occurredAt: string | null;
    contentText: string;
    contentHash: string;
    rawFileId: string | null;
    chunkCount: number;
    attachments: HarnessAttachmentView[];
}

export interface HarnessDshDetail {
    sourceSessionId: string;
    parentSessionId: string | null;
    origin: string | null;
    delegationDepth: number;
    formatVersion: number;
    adapterVersion: string;
    normalizedSchemaVersion: string;
    title: string | null;
    cwdLabel: string | null;
    startedAt: string | null;
    endedAt: string | null;
    agentPreset: string | null;
    completeness: string;
    edges: {
        parentSessionId: string;
        childSessionId: string;
        relationType: string;
        depth: number;
        sourceSeq: number;
    }[];
    tasks: {
        teamId: string;
        taskId: string;
        revision: number;
        subject: string;
        description: string;
        status: string;
        ownerId: string | null;
        ownerName: string | null;
        blockedBy: string;
        writeScopes: string;
        sourceSeqFirst: number;
        sourceSeqLast: number;
        deleted: boolean;
    }[];
    todos: {
        snapshotSeq: number;
        position: number;
        content: string;
        status: string;
    }[];
    subagents: {
        childSessionId: string | null;
        kind: string;
        label: string | null;
        mode: string | null;
        edgeMatched: boolean;
        sourceSeq: number;
    }[];
    approvals: {
        approvalId: string | null;
        asked: HarnessDshEventRef | null;
        decided: HarnessDshEventRef | null;
        paired: boolean;
    }[];
    jobs: {
        jobId: string | null;
        registered: HarnessDshEventRef | null;
        settled: HarnessDshEventRef | null;
        paired: boolean;
    }[];
    diffs: {
        ref: string;
        sourceSeq: number;
        eventType: string;
        toolName: string | null;
        occurredAt: string | null;
        summary: string;
        payloadTruncated: boolean;
    }[];
}

export interface HarnessDshEventRef {
    sourceSeq: number;
    eventType: string;
    toolName: string | null;
    occurredAt: string | null;
    summary: string;
    dataJson: string;
    payloadTruncated: boolean;
}

export interface HarnessSessionDetailView {
    session: HarnessSessionView;
    events: HarnessEventView[];
    dsh: HarnessDshDetail | null;
    dshUnavailableReason: string | null;
}

export interface HarnessImportOutcome {
    sourceSessionId: string;
    status: string;
    eventCount: number;
    chunkCount: number;
    attachmentCount: number;
    errorCode: string | null;
    errorDetail: string | null;
}

export interface HarnessImportIssue {
    sourceSessionId: string;
    phase: string;
    code: string;
    detail: string;
}

export interface HarnessImportReport {
    dryRun: boolean;
    sourceKind: string;
    listed: number;
    imported: number;
    skipped: number;
    failed: number;
    eventCount: number;
    chunkCount: number;
    attachmentCount: number;
    outcomes: HarnessImportOutcome[];
    issues: HarnessImportIssue[];
}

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
    return request<HarnessCatalogView>(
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
}

export async function readHarnessSession(
    sessionId: string,
    includeDsh = true,
): Promise<HarnessSessionDetailView> {
    return request<HarnessSessionDetailView>(
        `/harness/history/sessions/${encodeURIComponent(sessionId)}${queryString({
            includeDsh: includeDsh ? "true" : "false",
        })}`,
        { headers: scopedHeaders() },
    );
}

export async function runHarnessImport(
    sourceKind: string | undefined,
    dryRun: boolean,
): Promise<HarnessImportReport> {
    const query = queryString({
        sourceKind,
        dryRun: dryRun ? "true" : "false",
    });
    return request<HarnessImportReport>(`/harness/imports${query}`, {
        method: "POST",
        headers: scopedHeaders(),
    });
}
