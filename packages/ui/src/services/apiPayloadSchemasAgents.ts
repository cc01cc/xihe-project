import { array, nullable, number, object, optional, picklist, string } from "valibot";
import type { GenericSchema } from "valibot";
import type { components } from "../types/generated/openapi";

type Wire = components["schemas"];

const agentTemplateScopeSchema = picklist([
    "instance",
    "workspace-default",
    "user",
    "workspace",
] as const);

const agentTemplateListRowSchema = object({
    id: string(),
    name: string(),
    description: string(),
    systemPrompt: string(),
    toolMode: picklist(["none", "workspace"] as const),
    presetId: string(),
    scope: agentTemplateScopeSchema,
    version: number(),
    status: picklist(["active", "archived"] as const),
    category: optional(string()),
    template_kind: optional(string()),
    provider: optional(string()),
    model: optional(string()),
});

export const agentTemplateLayerResponseSchema: GenericSchema<Wire["AgentTemplateListView"]> =
    object({
        layer: picklist(["instance", "user", "workspace", "workspace-default"] as const),
        workspaceId: nullable(string()),
        templates: array(agentTemplateListRowSchema),
    });
