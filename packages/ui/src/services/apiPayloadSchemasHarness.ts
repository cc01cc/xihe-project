import { array, boolean, nullable, number, object, picklist, string } from "valibot";
import type { GenericSchema } from "valibot";
import type {
    HarnessCatalogView,
    HarnessImportIssue,
    HarnessImportOutcome,
    HarnessImportReport,
    HarnessSessionDetailView,
} from "../features/harness/lib/harnessHistoryWire";

const nullableString = nullable(string());
const nullableNumber = nullable(number());

const harnessSourceSchema: GenericSchema<HarnessCatalogView["sources"][number]> = object({
    id: string(),
    sourceKind: string(),
    sourceId: string(),
    label: string(),
    formatFamily: nullableString,
    formatVersion: nullableNumber,
    adapterVersion: nullableString,
    detectionConfidence: nullableString,
    detectionEvidence: nullableString,
    unverified: boolean(),
    createdAt: nullableString,
    lastImportAt: nullableString,
});

const harnessSessionSchema: GenericSchema<HarnessCatalogView["sessions"][number]> = object({
    sessionId: string(),
    sourceKind: string(),
    sourceId: nullableString,
    sourceLabel: nullableString,
    sourceSessionId: string(),
    title: nullableString,
    cwdLabel: nullableString,
    startedAt: nullableString,
    endedAt: nullableString,
    visibility: picklist(["private", "workspace_shared"] as const),
    ownerPrincipalId: string(),
    lastImportedAt: nullableString,
    formatFamily: nullableString,
    formatVersion: nullableNumber,
    adapterVersion: nullableString,
    normalizedSchemaVersion: nullableString,
    completeness: nullable(picklist(["full", "partial", "metadata_only", "unknown"] as const)),
    projectionDomain: nullableString,
    detectionConfidence: nullableString,
    detectionEvidence: nullableString,
    metadataOnly: boolean(),
    unverified: boolean(),
});

const harnessDetectionSchema: GenericSchema<HarnessCatalogView["detections"][number]> = object({
    sourceSessionId: string(),
    sourceKind: string(),
    status: string(),
    completeness: nullableString,
    formatFamily: nullableString,
    formatVersion: nullableNumber,
    adapterVersion: nullableString,
    normalizedSchemaVersion: nullableString,
    projectionDomain: nullableString,
    detectionConfidence: nullableString,
    detectionEvidence: nullableString,
    errorCode: nullableString,
    errorDetail: nullableString,
    eventCount: number(),
    chunkCount: number(),
    attachmentCount: number(),
    metadataOnly: boolean(),
    unverified: boolean(),
    startedAt: nullableString,
    finishedAt: nullableString,
});

const harnessStatsSchema = object({
    sourceCount: number(),
    sessionCount: number(),
    detectionCount: number(),
    metadataOnlyCount: number(),
    unverifiedCount: number(),
});

export const harnessCatalogSchema: GenericSchema<HarnessCatalogView> = object({
    generatedAt: string(),
    sources: array(harnessSourceSchema),
    sessions: array(harnessSessionSchema),
    detections: array(harnessDetectionSchema),
    stats: harnessStatsSchema,
});

const harnessAttachmentSchema = object({
    linkId: string(),
    fileId: nullableString,
    status: string(),
    sourceKind: string(),
    sourceRef: string(),
    originalName: nullableString,
    mimeType: nullableString,
    sizeBytes: number(),
    href: nullableString,
});

const harnessEventSchema = object({
    eventId: string(),
    sequence: number(),
    role: nullableString,
    eventType: nullableString,
    toolName: nullableString,
    occurredAt: nullableString,
    contentText: string(),
    contentHash: string(),
    rawFileId: nullableString,
    chunkCount: number(),
    attachments: array(harnessAttachmentSchema),
});

const harnessDshEventRefSchema = object({
    sourceSeq: number(),
    eventType: string(),
    toolName: nullableString,
    occurredAt: nullableString,
    summary: string(),
    dataJson: string(),
    payloadTruncated: boolean(),
});

const harnessDshEdgeSchema = object({
    parentSessionId: string(),
    childSessionId: string(),
    relationType: string(),
    depth: number(),
    sourceSeq: number(),
});

const harnessDshTaskSchema = object({
    teamId: string(),
    taskId: string(),
    revision: number(),
    subject: string(),
    description: string(),
    status: string(),
    ownerId: nullableString,
    ownerName: nullableString,
    blockedBy: string(),
    writeScopes: string(),
    sourceSeqFirst: number(),
    sourceSeqLast: number(),
    deleted: boolean(),
});

const harnessDshTodoSchema = object({
    snapshotSeq: number(),
    position: number(),
    content: string(),
    status: string(),
});

const harnessDshSubagentSchema = object({
    childSessionId: nullableString,
    kind: picklist(["catalog", "descriptor"] as const),
    label: nullableString,
    mode: nullableString,
    edgeMatched: boolean(),
    sourceSeq: number(),
});

const harnessDshApprovalSchema = object({
    approvalId: nullableString,
    asked: nullable(harnessDshEventRefSchema),
    decided: nullable(harnessDshEventRefSchema),
    paired: boolean(),
});

const harnessDshJobSchema = object({
    jobId: nullableString,
    registered: nullable(harnessDshEventRefSchema),
    settled: nullable(harnessDshEventRefSchema),
    paired: boolean(),
});

const harnessDshDiffSchema = object({
    ref: string(),
    sourceSeq: number(),
    eventType: string(),
    toolName: nullableString,
    occurredAt: nullableString,
    summary: string(),
    payloadTruncated: boolean(),
});

const harnessDshDetailSchema = object({
    sourceSessionId: string(),
    parentSessionId: nullableString,
    origin: nullableString,
    delegationDepth: number(),
    formatVersion: number(),
    adapterVersion: string(),
    normalizedSchemaVersion: string(),
    title: nullableString,
    cwdLabel: nullableString,
    startedAt: nullableString,
    endedAt: nullableString,
    agentPreset: nullableString,
    completeness: picklist(["full", "partial", "metadata_only"] as const),
    edges: array(harnessDshEdgeSchema),
    tasks: array(harnessDshTaskSchema),
    todos: array(harnessDshTodoSchema),
    subagents: array(harnessDshSubagentSchema),
    approvals: array(harnessDshApprovalSchema),
    jobs: array(harnessDshJobSchema),
    diffs: array(harnessDshDiffSchema),
});

export const harnessSessionDetailSchema: GenericSchema<HarnessSessionDetailView> = object({
    session: harnessSessionSchema,
    events: array(harnessEventSchema),
    dsh: nullable(harnessDshDetailSchema),
    dshUnavailableReason: nullable(picklist(["DSH_PROJECTION_MISSING"] as const)),
});

const harnessImportOutcomeSchema: GenericSchema<HarnessImportOutcome> = object({
    sourceSessionId: string(),
    status: picklist([
        "IMPORTED",
        "WOULD_IMPORT",
        "SKIPPED",
        "WOULD_SKIP",
        "METADATA_ONLY",
        "FAILED",
    ] as const),
    eventCount: number(),
    chunkCount: number(),
    attachmentCount: number(),
    errorCode: nullableString,
    errorDetail: nullableString,
});

const harnessImportIssueSchema: GenericSchema<HarnessImportIssue> = object({
    sourceSessionId: string(),
    sourceEventId: string(),
    code: string(),
    detail: string(),
});

export const harnessImportReportSchema: GenericSchema<HarnessImportReport> = object({
    dryRun: boolean(),
    sourceKind: string(),
    listed: number(),
    imported: number(),
    skipped: number(),
    failed: number(),
    eventCount: number(),
    chunkCount: number(),
    attachmentCount: number(),
    outcomes: array(harnessImportOutcomeSchema),
    issues: array(harnessImportIssueSchema),
});
