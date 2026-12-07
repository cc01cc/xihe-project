import { describe, expect, it } from "vitest";
import {
    ApiPayloadValidationError,
    parseAgentTemplateLayerPayload,
    parseConfigMetaPayload,
    parseConfigWithMetaPayload,
    parseHarnessCatalogPayload,
    parseHarnessImportPayload,
    parseHarnessSessionPayload,
    parseInstanceManifestPayload,
} from "../apiPayloadValidation";
import type { ApiPayloadBoundary } from "../apiPayloadValidation";

const AGENT_TEMPLATE = {
    id: "11111111-2222-4333-8444-555555555555",
    name: "Workspace Reader",
    description: "Reads project files",
    systemPrompt: "Answer using project sources.",
    toolMode: "workspace" as const,
    presetId: "33333333-4444-4555-8666-777777777777",
    scope: "user" as const,
    version: 2,
    status: "active" as const,
};

const MANIFEST = {
    schemaVersion: 1,
    instanceId: "11111111-1111-4111-8111-111111111111",
    purpose: "ops",
    description: "main",
    dataRoot: "G:/private/instance",
    versions: { app: "1.0.0", pg: "17", node: "24", mxc: "1.0" },
    ports: { ui: 1, cp: 2, agent: 3, runtime: 4, pg: 5 },
    storageRoots: [
        {
            rootId: "default",
            kind: "local",
            path: "G:/xihe/blobs",
            quotaBytes: 1024,
            priority: 0,
            enabled: true,
        },
    ],
    labels: {},
    notes: [],
    revision: 9,
    sha256: "c".repeat(64),
    createdAt: "2026-12-06T00:00:00Z",
    updatedAt: "2026-12-07T00:00:00Z",
};

const HARNESS_SESSION = {
    sessionId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    sourceKind: "dsh",
    sourceId: "dsh-source",
    sourceLabel: "DSH",
    sourceSessionId: "session.v4/root",
    title: "Root session",
    cwdLabel: "/work/project",
    startedAt: "2026-12-01T00:00:00Z",
    endedAt: "2026-12-01T01:00:00Z",
    visibility: "private",
    ownerPrincipalId: "11111111-1111-4111-8111-111111111111",
    lastImportedAt: "2026-12-07T00:00:00Z",
    formatFamily: "dsh.session",
    formatVersion: 4,
    adapterVersion: "dsh-adapter/2",
    normalizedSchemaVersion: "harness-dsh-v4/1",
    completeness: "metadata_only",
    projectionDomain: "harness_dsh_v4",
    detectionConfidence: "low",
    detectionEvidence: "header ambiguous",
    metadataOnly: true,
    unverified: true,
};

const HARNESS_CATALOG = {
    generatedAt: "2026-12-07T00:00:00Z",
    sources: [
        {
            id: "source-1",
            sourceKind: "dsh",
            sourceId: "dsh-source",
            label: "DSH",
            formatFamily: "dsh.session",
            formatVersion: 4,
            adapterVersion: "dsh-adapter/2",
            detectionConfidence: "low",
            detectionEvidence: "header ambiguous",
            unverified: true,
            createdAt: "2026-12-01T00:00:00Z",
            lastImportAt: "2026-12-07T00:00:00Z",
        },
    ],
    sessions: [HARNESS_SESSION],
    detections: [
        {
            sourceSessionId: "session.v4/root",
            sourceKind: "dsh",
            status: "metadata_only",
            completeness: "metadata_only",
            formatFamily: "dsh.session",
            formatVersion: 4,
            adapterVersion: "dsh-adapter/2",
            normalizedSchemaVersion: null,
            projectionDomain: null,
            detectionConfidence: "low",
            detectionEvidence: "header ambiguous",
            errorCode: "HARNESS_FORMAT_UNVERIFIED",
            errorDetail: "header ambiguous",
            eventCount: 0,
            chunkCount: 0,
            attachmentCount: 0,
            metadataOnly: true,
            unverified: true,
            startedAt: "2026-12-07T00:00:00Z",
            finishedAt: "2026-12-07T00:00:01Z",
        },
    ],
    stats: {
        sourceCount: 1,
        sessionCount: 1,
        detectionCount: 1,
        metadataOnlyCount: 1,
        unverifiedCount: 1,
    },
};

function invalid(parse: () => unknown, boundary: ApiPayloadBoundary): ApiPayloadValidationError {
    try {
        parse();
    } catch (cause) {
        expect(cause).toBeInstanceOf(ApiPayloadValidationError);
        const error = cause as ApiPayloadValidationError;
        expect(error.code).toBe("API_PAYLOAD_INVALID");
        expect(error.boundary).toBe(boundary);
        return error;
    }
    throw new Error("Expected payload validation to fail");
}

describe("API payload validation", () => {
    it("accepts the generated Agent template envelope and rejects malformed rows", () => {
        expect(
            parseAgentTemplateLayerPayload({
                layer: "user",
                workspaceId: null,
                templates: [AGENT_TEMPLATE],
            }).templates,
        ).toHaveLength(1);

        invalid(() => parseAgentTemplateLayerPayload({}), "agent-templates");
        invalid(
            () =>
                parseAgentTemplateLayerPayload({
                    layer: "user",
                    workspaceId: null,
                    templates: [{ ...AGENT_TEMPLATE, toolMode: "all" }],
                }),
            "agent-templates",
        );
    });

    it("rejects missing manifest fields and nested storage-root type errors", () => {
        expect(parseInstanceManifestPayload(MANIFEST).storageRoots[0]?.rootId).toBe("default");

        invalid(() => parseInstanceManifestPayload({}), "instance-manifest");
        invalid(
            () =>
                parseInstanceManifestPayload({
                    ...MANIFEST,
                    storageRoots: [{ ...MANIFEST.storageRoots[0], quotaBytes: "1024" }],
                }),
            "instance-manifest",
        );
    });

    it("rejects malformed config envelopes instead of returning an empty map", () => {
        expect(
            parseConfigWithMetaPayload({
                domain: "model-config",
                entries: { templates: "[]" },
                envOverridden: {},
            }).entries,
        ).toEqual({ templates: "[]" });

        invalid(() => parseConfigWithMetaPayload({}), "config");
        invalid(
            () =>
                parseConfigWithMetaPayload({
                    domain: "model-config",
                    entries: { templates: [] },
                    envOverridden: {},
                }),
            "config",
        );
        invalid(
            () =>
                parseConfigMetaPayload({
                    domain: "model-config",
                    layer: "user",
                    keys: [{ key: "templates", source: "user" }],
                }),
            "config",
        );
    });

    it("rejects malformed harness catalogs, details and import reports", () => {
        expect(parseHarnessCatalogPayload(HARNESS_CATALOG).sessions).toHaveLength(1);
        expect(
            parseHarnessSessionPayload({
                session: HARNESS_SESSION,
                events: [],
                dsh: null,
                dshUnavailableReason: null,
            }).events,
        ).toEqual([]);
        expect(
            parseHarnessImportPayload({
                dryRun: true,
                sourceKind: "dsh",
                listed: 0,
                imported: 0,
                skipped: 0,
                failed: 0,
                eventCount: 0,
                chunkCount: 0,
                attachmentCount: 0,
                outcomes: [],
                issues: [],
            }).outcomes,
        ).toEqual([]);

        invalid(() => parseHarnessCatalogPayload({}), "harness-history");
        invalid(
            () =>
                parseHarnessCatalogPayload({
                    ...HARNESS_CATALOG,
                    detections: [{ ...HARNESS_CATALOG.detections[0], eventCount: "0" }],
                }),
            "harness-history",
        );
        invalid(
            () =>
                parseHarnessSessionPayload({
                    session: { ...HARNESS_SESSION, sessionId: 1 },
                    events: [],
                    dsh: null,
                    dshUnavailableReason: null,
                }),
            "harness-session",
        );
        invalid(
            () =>
                parseHarnessImportPayload({
                    dryRun: true,
                    outcomes: [],
                    issues: [],
                }),
            "harness-import",
        );
    });
});
