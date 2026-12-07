import * as v from "valibot";
import type {
    HarnessCatalogView,
    HarnessImportIssue,
    HarnessImportOutcome,
    HarnessImportReport,
    HarnessSessionDetailView,
} from "../features/harness/lib/harnessHistoryWire";

const nullableString = v.nullable(v.string());
const nullableNumber = v.nullable(v.number());

const harnessSourceSchema: v.GenericSchema<HarnessCatalogView["sources"][number]> = v.object({
    id: v.string(),
    sourceKind: v.string(),
    sourceId: v.string(),
    label: v.string(),
    formatFamily: nullableString,
    formatVersion: nullableNumber,
    adapterVersion: nullableString,
    detectionConfidence: nullableString,
    detectionEvidence: nullableString,
    unverified: v.boolean(),
    createdAt: nullableString,
    lastImportAt: nullableString,
});

const harnessSessionSchema: v.GenericSchema<HarnessCatalogView["sessions"][number]> = v.object({
    sessionId: v.string(),
    sourceKind: v.string(),
    sourceId: nullableString,
    sourceLabel: nullableString,
    sourceSessionId: v.string(),
    title: nullableString,
    cwdLabel: nullableString,
    startedAt: nullableString,
    endedAt: nullableString,
    visibility: v.picklist(["private", "workspace_shared"] as const),
    ownerPrincipalId: v.string(),
    lastImportedAt: nullableString,
    formatFamily: nullableString,
    formatVersion: nullableNumber,
    adapterVersion: nullableString,
    normalizedSchemaVersion: nullableString,
    completeness: v.nullable(v.picklist(["full", "partial", "metadata_only", "unknown"] as const)),
    projectionDomain: nullableString,
    detectionConfidence: nullableString,
    detectionEvidence: nullableString,
    metadataOnly: v.boolean(),
    unverified: v.boolean(),
});

const harnessDetectionSchema: v.GenericSchema<HarnessCatalogView["detections"][number]> = v.object({
    sourceSessionId: v.string(),
    sourceKind: v.string(),
    status: v.string(),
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
    eventCount: v.number(),
    chunkCount: v.number(),
    attachmentCount: v.number(),
    metadataOnly: v.boolean(),
    unverified: v.boolean(),
    startedAt: nullableString,
    finishedAt: nullableString,
});

const harnessStatsSchema = v.object({
    sourceCount: v.number(),
    sessionCount: v.number(),
    detectionCount: v.number(),
    metadataOnlyCount: v.number(),
    unverifiedCount: v.number(),
});

export const harnessCatalogSchema: v.GenericSchema<HarnessCatalogView> = v.object({
    generatedAt: v.string(),
    sources: v.array(harnessSourceSchema),
    sessions: v.array(harnessSessionSchema),
    detections: v.array(harnessDetectionSchema),
    stats: harnessStatsSchema,
});

const harnessAttachmentSchema = v.object({
    linkId: v.string(),
    fileId: nullableString,
    status: v.string(),
    sourceKind: v.string(),
    sourceRef: v.string(),
    originalName: nullableString,
    mimeType: nullableString,
    sizeBytes: v.number(),
    href: nullableString,
});

const harnessEventSchema = v.object({
    eventId: v.string(),
    sequence: v.number(),
    role: nullableString,
    eventType: nullableString,
    toolName: nullableString,
    occurredAt: nullableString,
    contentText: v.string(),
    contentHash: v.string(),
    rawFileId: nullableString,
    chunkCount: v.number(),
    attachments: v.array(harnessAttachmentSchema),
});

const harnessDshEventRefSchema = v.object({
    sourceSeq: v.number(),
    eventType: v.string(),
    toolName: nullableString,
    occurredAt: nullableString,
    summary: v.string(),
    dataJson: v.string(),
    payloadTruncated: v.boolean(),
});

const harnessDshEdgeSchema = v.object({
    parentSessionId: v.string(),
    childSessionId: v.string(),
    relationType: v.string(),
    depth: v.number(),
    sourceSeq: v.number(),
});

const harnessDshTaskSchema = v.object({
    teamId: v.string(),
    taskId: v.string(),
    revision: v.number(),
    subject: v.string(),
    description: v.string(),
    status: v.string(),
    ownerId: nullableString,
    ownerName: nullableString,
    blockedBy: v.string(),
    writeScopes: v.string(),
    sourceSeqFirst: v.number(),
    sourceSeqLast: v.number(),
    deleted: v.boolean(),
});

const harnessDshTodoSchema = v.object({
    snapshotSeq: v.number(),
    position: v.number(),
    content: v.string(),
    status: v.string(),
});

const harnessDshSubagentSchema = v.object({
    childSessionId: nullableString,
    kind: v.picklist(["catalog", "descriptor"] as const),
    label: nullableString,
    mode: nullableString,
    edgeMatched: v.boolean(),
    sourceSeq: v.number(),
});

const harnessDshApprovalSchema = v.object({
    approvalId: nullableString,
    asked: v.nullable(harnessDshEventRefSchema),
    decided: v.nullable(harnessDshEventRefSchema),
    paired: v.boolean(),
});

const harnessDshJobSchema = v.object({
    jobId: nullableString,
    registered: v.nullable(harnessDshEventRefSchema),
    settled: v.nullable(harnessDshEventRefSchema),
    paired: v.boolean(),
});

const harnessDshDiffSchema = v.object({
    ref: v.string(),
    sourceSeq: v.number(),
    eventType: v.string(),
    toolName: nullableString,
    occurredAt: nullableString,
    summary: v.string(),
    payloadTruncated: v.boolean(),
});

const harnessDshDetailSchema = v.object({
    sourceSessionId: v.string(),
    parentSessionId: nullableString,
    origin: nullableString,
    delegationDepth: v.number(),
    formatVersion: v.number(),
    adapterVersion: v.string(),
    normalizedSchemaVersion: v.string(),
    title: nullableString,
    cwdLabel: nullableString,
    startedAt: nullableString,
    endedAt: nullableString,
    agentPreset: nullableString,
    completeness: v.picklist(["full", "partial", "metadata_only"] as const),
    edges: v.array(harnessDshEdgeSchema),
    tasks: v.array(harnessDshTaskSchema),
    todos: v.array(harnessDshTodoSchema),
    subagents: v.array(harnessDshSubagentSchema),
    approvals: v.array(harnessDshApprovalSchema),
    jobs: v.array(harnessDshJobSchema),
    diffs: v.array(harnessDshDiffSchema),
});

export const harnessSessionDetailSchema: v.GenericSchema<HarnessSessionDetailView> = v.object({
    session: harnessSessionSchema,
    events: v.array(harnessEventSchema),
    dsh: v.nullable(harnessDshDetailSchema),
    dshUnavailableReason: v.nullable(v.picklist(["DSH_PROJECTION_MISSING"] as const)),
});

const harnessImportOutcomeSchema: v.GenericSchema<HarnessImportOutcome> = v.object({
    sourceSessionId: v.string(),
    status: v.picklist([
        "IMPORTED",
        "WOULD_IMPORT",
        "SKIPPED",
        "WOULD_SKIP",
        "METADATA_ONLY",
        "FAILED",
    ] as const),
    eventCount: v.number(),
    chunkCount: v.number(),
    attachmentCount: v.number(),
    errorCode: nullableString,
    errorDetail: nullableString,
});

const harnessImportIssueSchema: v.GenericSchema<HarnessImportIssue> = v.object({
    sourceSessionId: v.string(),
    sourceEventId: v.string(),
    code: v.string(),
    detail: v.string(),
});

export const harnessImportReportSchema: v.GenericSchema<HarnessImportReport> = v.object({
    dryRun: v.boolean(),
    sourceKind: v.string(),
    listed: v.number(),
    imported: v.number(),
    skipped: v.number(),
    failed: v.number(),
    eventCount: v.number(),
    chunkCount: v.number(),
    attachmentCount: v.number(),
    outcomes: v.array(harnessImportOutcomeSchema),
    issues: v.array(harnessImportIssueSchema),
});
