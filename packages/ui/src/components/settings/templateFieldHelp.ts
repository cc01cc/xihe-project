/**
 * Display metadata for the request-template fields and the `${xh.*}` slots.
 *
 * <p>The slot names/types mirror `spec/fixtures/xh-variables.json`; a unit test keeps the
 * name set equal so this help surface cannot silently drift from the CP/Agent contract.</p>
 */
import type { I18nKey } from "@/i18n/generated/I18nKey";

export const TEMPLATE_FIELD_HELP_KEYS = [
    "id",
    "version",
    "name",
    "description",
    "apiTypeId",
    "apiTypeVersion",
    "bodySource",
    "status",
] as const;

export type TemplateFieldHelpKey = (typeof TEMPLATE_FIELD_HELP_KEYS)[number];

export const TEMPLATE_FIELD_HELP_LABEL_KEYS: Record<TemplateFieldHelpKey, I18nKey> = {
    id: "resources.modelTemplates.help.fields.id.label",
    version: "resources.modelTemplates.help.fields.version.label",
    name: "resources.modelTemplates.help.fields.name.label",
    description: "resources.modelTemplates.help.fields.description.label",
    apiTypeId: "resources.modelTemplates.help.fields.apiTypeId.label",
    apiTypeVersion: "resources.modelTemplates.help.fields.apiTypeVersion.label",
    bodySource: "resources.modelTemplates.help.fields.bodySource.label",
    status: "resources.modelTemplates.help.fields.status.label",
};

export const TEMPLATE_FIELD_HELP_DESCRIPTION_KEYS: Record<TemplateFieldHelpKey, I18nKey> = {
    id: "resources.modelTemplates.help.fields.id.description",
    version: "resources.modelTemplates.help.fields.version.description",
    name: "resources.modelTemplates.help.fields.name.description",
    description: "resources.modelTemplates.help.fields.description.description",
    apiTypeId: "resources.modelTemplates.help.fields.apiTypeId.description",
    apiTypeVersion: "resources.modelTemplates.help.fields.apiTypeVersion.description",
    bodySource: "resources.modelTemplates.help.fields.bodySource.description",
    status: "resources.modelTemplates.help.fields.status.description",
};

export interface XhVariableHelpEntry {
    name: string;
    type: "str" | "list";
    cpClass: "scalar" | "history" | "tools" | "rag";
    sample: string;
    descriptionKey: I18nKey;
    positionKey: I18nKey;
}

export const XH_VARIABLE_HELP: readonly XhVariableHelpEntry[] = [
    {
        name: "user_input",
        type: "str",
        cpClass: "scalar",
        sample: '"hi"',
        descriptionKey: "resources.modelTemplates.help.variables.user_input.description",
        positionKey: "resources.modelTemplates.help.variables.user_input.position",
    },
    {
        name: "agent_instructions",
        type: "str",
        cpClass: "scalar",
        sample: '"SYS"',
        descriptionKey: "resources.modelTemplates.help.variables.agent_instructions.description",
        positionKey: "resources.modelTemplates.help.variables.agent_instructions.position",
    },
    {
        name: "skill_catalog",
        type: "str",
        cpClass: "scalar",
        sample: '"SKILLS"',
        descriptionKey: "resources.modelTemplates.help.variables.skill_catalog.description",
        positionKey: "resources.modelTemplates.help.variables.skill_catalog.position",
    },
    {
        name: "agent_memory",
        type: "str",
        cpClass: "scalar",
        sample: '"MEMORY"',
        descriptionKey: "resources.modelTemplates.help.variables.agent_memory.description",
        positionKey: "resources.modelTemplates.help.variables.agent_memory.position",
    },
    {
        name: "model",
        type: "str",
        cpClass: "scalar",
        sample: '"test-model"',
        descriptionKey: "resources.modelTemplates.help.variables.model.description",
        positionKey: "resources.modelTemplates.help.variables.model.position",
    },
    {
        name: "conversation_history",
        type: "list",
        cpClass: "history",
        sample: '[{"role":"user","content":"HIST"}]',
        descriptionKey: "resources.modelTemplates.help.variables.conversation_history.description",
        positionKey: "resources.modelTemplates.help.variables.conversation_history.position",
    },
    {
        name: "tools",
        type: "list",
        cpClass: "tools",
        sample: '[{"type":"function","function":{"name":"t1"}}]',
        descriptionKey: "resources.modelTemplates.help.variables.tools.description",
        positionKey: "resources.modelTemplates.help.variables.tools.position",
    },
    {
        name: "rag_context",
        type: "str",
        cpClass: "rag",
        sample: '"RAG"',
        descriptionKey: "resources.modelTemplates.help.variables.rag_context.description",
        positionKey: "resources.modelTemplates.help.variables.rag_context.position",
    },
];

export function variableHelpDescriptionKey(name: string): I18nKey | null {
    return XH_VARIABLE_HELP.find((entry) => entry.name === name)?.descriptionKey ?? null;
}
