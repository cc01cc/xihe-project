import * as v from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const agentTemplateScopeSchema = v.picklist([
    "instance",
    "workspace-default",
    "user",
    "workspace",
] as const);

const agentTemplateListRowSchema = v.object({
    id: v.string(),
    name: v.string(),
    description: v.string(),
    systemPrompt: v.string(),
    toolMode: v.picklist(["none", "workspace"] as const),
    presetId: v.string(),
    scope: agentTemplateScopeSchema,
    version: v.number(),
    status: v.picklist(["active", "archived"] as const),
    category: v.optional(v.string()),
    template_kind: v.optional(v.string()),
    provider: v.optional(v.string()),
    model: v.optional(v.string()),
});

export const agentTemplateLayerResponseSchema: v.GenericSchema<Wire["AgentTemplateListView"]> =
    v.object({
        layer: v.picklist(["instance", "user", "workspace", "workspace-default"] as const),
        workspaceId: v.nullable(v.string()),
        templates: v.array(agentTemplateListRowSchema),
    });
