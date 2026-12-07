import * as v from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const optionalNullableNumber = v.optional(v.nullable(v.number()));
const optionalNullableString = v.optional(v.nullable(v.string()));
const writableReasonSchema = v.nullable(
    v.picklist(["ENV_LOCKED", "ADMIN_LOCKED", "LAYER_NOT_WRITABLE"] as const),
);

const configBoundSchema = v.object({
    key: v.string(),
    leaf: v.string(),
    min: optionalNullableNumber,
    max: optionalNullableNumber,
    unit: optionalNullableString,
});

const configKeyMetaSchema = v.object({
    key: v.string(),
    source: v.string(),
    locked: v.boolean(),
    writable: v.boolean(),
    reason: writableReasonSchema,
    instanceEligible: v.boolean(),
    defaultPresent: v.boolean(),
    overridable: v.boolean(),
    adminLocked: v.boolean(),
    lockReason: optionalNullableString,
    bounds: v.array(configBoundSchema),
});

export const configWithMetaSchema: v.GenericSchema<Wire["GetConfigWithMeta"]> = v.object({
    domain: v.string(),
    entries: v.record(v.string(), v.string()),
    envOverridden: v.record(v.string(), v.string()),
});

export const configMetaViewSchema: v.GenericSchema<Wire["ConfigMetaView"]> = v.object({
    domain: v.string(),
    layer: v.picklist(["instance", "user", "workspace-default"] as const),
    keys: v.array(configKeyMetaSchema),
});
