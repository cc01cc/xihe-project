import {
    array,
    boolean,
    nullable,
    number,
    object,
    optional,
    picklist,
    record,
    string,
} from "valibot";
import type { GenericSchema } from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const optionalNullableNumber = optional(nullable(number()));
const optionalNullableString = optional(nullable(string()));
const writableReasonSchema = nullable(
    picklist(["ENV_LOCKED", "ADMIN_LOCKED", "LAYER_NOT_WRITABLE"] as const),
);

const configBoundSchema = object({
    key: string(),
    leaf: string(),
    min: optionalNullableNumber,
    max: optionalNullableNumber,
    unit: optionalNullableString,
});

const configKeyMetaSchema = object({
    key: string(),
    source: string(),
    locked: boolean(),
    writable: boolean(),
    reason: writableReasonSchema,
    instanceEligible: boolean(),
    defaultPresent: boolean(),
    overridable: boolean(),
    adminLocked: boolean(),
    lockReason: optionalNullableString,
    bounds: array(configBoundSchema),
});

export const configWithMetaSchema: GenericSchema<Wire["GetConfigWithMeta"]> = object({
    domain: string(),
    entries: record(string(), string()),
    envOverridden: record(string(), string()),
});

export const configMetaViewSchema: GenericSchema<Wire["ConfigMetaView"]> = object({
    domain: string(),
    layer: picklist(["instance", "user", "workspace-default"] as const),
    keys: array(configKeyMetaSchema),
});
