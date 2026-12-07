import * as v from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const manifestStorageRootSchema = v.object({
    rootId: v.string(),
    kind: v.string(),
    path: v.string(),
    quotaBytes: v.number(),
    priority: v.number(),
    enabled: v.boolean(),
});

const manifestVersionsSchema = v.object({
    app: v.string(),
    pg: v.string(),
    node: v.string(),
    mxc: v.string(),
});

const manifestPortsSchema = v.object({
    ui: v.number(),
    cp: v.number(),
    agent: v.number(),
    runtime: v.number(),
    pg: v.number(),
});

const manifestNoteSchema = v.object({
    id: v.string(),
    path: v.nullable(v.string()),
    text: v.string(),
    author: v.string(),
    createdAt: v.string(),
});

export const instanceManifestSchema: v.GenericSchema<Wire["InstanceManifestView"]> = v.object({
    schemaVersion: v.number(),
    instanceId: v.string(),
    purpose: v.string(),
    description: v.string(),
    dataRoot: v.string(),
    versions: manifestVersionsSchema,
    ports: manifestPortsSchema,
    storageRoots: v.array(manifestStorageRootSchema),
    labels: v.record(v.string(), v.string()),
    notes: v.array(manifestNoteSchema),
    revision: v.number(),
    sha256: v.string(),
    createdAt: v.string(),
    updatedAt: v.string(),
});
