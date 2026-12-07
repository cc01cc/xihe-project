import { array, boolean, nullable, number, object, record, string } from "valibot";
import type { GenericSchema } from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const manifestStorageRootSchema = object({
    rootId: string(),
    kind: string(),
    path: string(),
    quotaBytes: number(),
    priority: number(),
    enabled: boolean(),
});

const manifestVersionsSchema = object({
    app: string(),
    pg: string(),
    node: string(),
    mxc: string(),
});

const manifestPortsSchema = object({
    ui: number(),
    cp: number(),
    agent: number(),
    runtime: number(),
    pg: number(),
});

const manifestNoteSchema = object({
    id: string(),
    path: nullable(string()),
    text: string(),
    author: string(),
    createdAt: string(),
});

export const instanceManifestSchema: GenericSchema<Wire["InstanceManifestView"]> = object({
    schemaVersion: number(),
    instanceId: string(),
    purpose: string(),
    description: string(),
    dataRoot: string(),
    versions: manifestVersionsSchema,
    ports: manifestPortsSchema,
    storageRoots: array(manifestStorageRootSchema),
    labels: record(string(), string()),
    notes: array(manifestNoteSchema),
    revision: number(),
    sha256: string(),
    createdAt: string(),
    updatedAt: string(),
});
