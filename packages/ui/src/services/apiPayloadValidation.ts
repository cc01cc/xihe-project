import type * as v from "valibot";
import { safeParse } from "valibot";
import type {
    HarnessCatalogView,
    HarnessImportReport,
    HarnessSessionDetailView,
} from "../features/harness/lib/harnessHistoryWire";
import type { components } from "../types/generated/openapi";
import { agentTemplateLayerResponseSchema } from "./apiPayloadSchemasAgents";
import { configMetaViewSchema, configWithMetaSchema } from "./apiPayloadSchemasConfig";
import {
    harnessCatalogSchema,
    harnessImportReportSchema,
    harnessSessionDetailSchema,
} from "./apiPayloadSchemasHarness";
import { instanceManifestSchema } from "./apiPayloadSchemasManifest";

type Wire = components["schemas"];

export type ApiPayloadBoundary =
    | "agent-templates"
    | "instance-manifest"
    | "config"
    | "harness-history"
    | "harness-session"
    | "harness-import";

/**
 * A malformed 200 payload is not a request failure and must not inherit a Problem shape.
 * Callers keep their existing localized fallback; this error carries the diagnostic path
 * for logs without exposing validation internals as user-facing prose.
 */
export class ApiPayloadValidationError extends Error {
    readonly code = "API_PAYLOAD_INVALID";
    readonly boundary: ApiPayloadBoundary;
    readonly detail: string;

    constructor(boundary: ApiPayloadBoundary, detail: string) {
        super(`Invalid API payload for ${boundary}: ${detail}`);
        this.name = "ApiPayloadValidationError";
        this.boundary = boundary;
        this.detail = detail;
    }
}

function issueDetail(issue: v.BaseIssue<unknown> | undefined): string {
    if (!issue) return "$: invalid payload";
    const path = (issue.path ?? [])
        .map((item) => {
            const key = (item as { key?: string | number }).key;
            return key === undefined ? "[]" : String(key);
        })
        .join(".");
    return `${path || "$"}: ${issue.message}`;
}

function parsePayload<T>(
    schema: v.GenericSchema<T>,
    raw: unknown,
    boundary: ApiPayloadBoundary,
): T {
    const parsed = safeParse(schema, raw);
    if (parsed.success) return parsed.output;
    throw new ApiPayloadValidationError(boundary, issueDetail(parsed.issues[0]));
}

export function parseAgentTemplateLayerPayload(raw: unknown): Wire["AgentTemplateListView"] {
    return parsePayload(agentTemplateLayerResponseSchema, raw, "agent-templates");
}

export function parseInstanceManifestPayload(raw: unknown): Wire["InstanceManifestView"] {
    return parsePayload(instanceManifestSchema, raw, "instance-manifest");
}

export function parseConfigWithMetaPayload(raw: unknown): Wire["GetConfigWithMeta"] {
    return parsePayload(configWithMetaSchema, raw, "config");
}

export function parseConfigMetaPayload(raw: unknown): Wire["ConfigMetaView"] {
    return parsePayload(configMetaViewSchema, raw, "config");
}

export function parseHarnessCatalogPayload(raw: unknown): HarnessCatalogView {
    return parsePayload(harnessCatalogSchema, raw, "harness-history");
}

export function parseHarnessSessionPayload(raw: unknown): HarnessSessionDetailView {
    return parsePayload(harnessSessionDetailSchema, raw, "harness-session");
}

export function parseHarnessImportPayload(raw: unknown): HarnessImportReport {
    return parsePayload(harnessImportReportSchema, raw, "harness-import");
}
