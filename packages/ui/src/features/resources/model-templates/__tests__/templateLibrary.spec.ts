import { describe, expect, it } from "vitest";
import type { ApiRequestTemplate } from "../../../../services/apiRequestTemplates";
import {
    attachConnectionLabels,
    buildFamilies,
    collectReferences,
    createTemplateDraft,
    diffBaseOptions,
    indexReferences,
    parseTemplateRows,
    prettyBody,
    refsForFamily,
    refsForRevision,
    withTemplateRow,
    type TemplateLayerEntries,
    type TemplateSessionPin,
} from "../templateLibrary";

function template(
    id: string,
    version: number,
    status: ApiRequestTemplate["status"],
    name: string,
): ApiRequestTemplate {
    return {
        id,
        version,
        name,
        description: `${name} description`,
        apiTypeId: "openai-chat-completions",
        apiTypeVersion: 1,
        bodySource: JSON.stringify({ model: "x", version }),
        status,
    };
}

const builtinV1 = template("builtin-1", 1, "draft", "OpenAI Chat");
const builtinV2 = template("builtin-1", 2, "published", "OpenAI Chat");
const customV1 = template("custom-1", 1, "published", "My OpenAI Chat");
const customV2 = template("custom-1", 2, "draft", "My OpenAI Chat");
const deploymentV1 = template("deployment-1", 1, "draft", "Deployment default");

const instanceRows = parseTemplateRows(
    { templates: JSON.stringify([builtinV1, builtinV2]) },
    "instance",
);
const userRows = parseTemplateRows({ templates: JSON.stringify([customV1, customV2]) }, "user");
const workspaceDefaultRows = parseTemplateRows(
    { templates: JSON.stringify([deploymentV1]) },
    "workspace-default",
);

describe("model request template projection", () => {
    it("groups revisions and keeps the latest published revision", () => {
        const families = buildFamilies([...instanceRows, ...userRows, ...workspaceDefaultRows]);

        expect(families).toHaveLength(3);
        const builtin = families.find((family) => family.id === "builtin-1");
        expect(builtin?.builtin).toBe(true);
        expect(builtin?.latest.version).toBe(2);
        expect(builtin?.latestPublished?.version).toBe(2);
        expect(builtin?.revisions.map((revision) => revision.version)).toEqual([2, 1]);

        const custom = families.find((family) => family.id === "custom-1");
        expect(custom?.builtin).toBe(false);
        expect(custom?.latest.status).toBe("draft");
        expect(custom?.latestPublished?.version).toBe(1);

        const deployment = families.find((family) => family.id === "deployment-1");
        expect(deployment?.layer).toBe("workspace-default");
        expect(deployment?.builtin).toBe(false);
    });

    it("collects connection defaults, model bindings and Session pins by pinned version", () => {
        const layers: TemplateLayerEntries[] = [
            {
                layer: "user",
                entries: {
                    connectionDefaultTemplates: JSON.stringify({
                        "conn-1": {
                            layer: "instance",
                            templateId: "builtin-1",
                            version: 2,
                        },
                    }),
                    providerModelBindings: JSON.stringify({
                        "conn-1": {
                            "gpt-4": {
                                layer: "user",
                                templateId: "custom-1",
                                version: 1,
                            },
                        },
                    }),
                },
            },
        ];
        const sessions: TemplateSessionPin[] = [
            {
                id: "session-1",
                title: "Chat one",
                layer: "workspace-default",
                templateId: "deployment-1",
                version: 1,
            },
        ];

        const references = attachConnectionLabels(collectReferences(layers, sessions), [
            { id: "conn-1", label: "Primary connection" },
        ]);
        expect(references).toHaveLength(3);
        expect(
            references.find((reference) => reference.kind === "connection-default"),
        ).toMatchObject({
            bindingLayer: "user",
            templateLayer: "instance",
            templateId: "builtin-1",
            version: 2,
            connectionLabel: "Primary connection",
        });
        expect(references.find((reference) => reference.kind === "model-binding")).toMatchObject({
            model: "gpt-4",
            templateId: "custom-1",
            version: 1,
        });
        expect(references.find((reference) => reference.kind === "session-pin")).toMatchObject({
            bindingLayer: "session",
            templateLayer: "workspace-default",
            sessionTitle: "Chat one",
        });

        const families = buildFamilies([...instanceRows, ...userRows, ...workspaceDefaultRows]);
        const builtin = families.find((family) => family.id === "builtin-1")!;
        const index = indexReferences(references);
        expect(refsForRevision(index, builtin.revisions[0]!)).toHaveLength(1);
        expect(refsForFamily(index, builtin)).toHaveLength(1);
    });

    it("offers previous-revision and built-in diff baselines", () => {
        const families = buildFamilies([...instanceRows, ...userRows]);
        const custom = families.find((family) => family.id === "custom-1")!;
        const options = diffBaseOptions(custom, custom.revisions[0]!, families);

        expect(options.map((option) => option.id)).toEqual(["previous", "builtin"]);
        expect(options[0]?.row.version).toBe(1);
        expect(options[1]?.row.version).toBe(2);
    });

    it("pretty-prints valid JSON and preserves invalid text verbatim", () => {
        expect(prettyBody('{"a":1}')).toBe('{\n  "a": 1\n}');
        expect(prettyBody("not-json")).toBe("not-json");
        expect(prettyBody("")).toBe("");
    });

    it("creates a draft copy and replaces the same revision when upserting", () => {
        const source = instanceRows[0]!;
        const draft = createTemplateDraft({
            source,
            name: "  My copy  ",
            description: "   ",
            bodySource: "{}",
            status: "draft",
            id: "00000000-0000-4000-8000-000000000001",
        });
        expect(draft).toMatchObject({
            id: "00000000-0000-4000-8000-000000000001",
            version: 1,
            name: "My copy",
            apiTypeId: source.apiTypeId,
            apiTypeVersion: source.apiTypeVersion,
            status: "draft",
        });
        expect(draft.description).toBeUndefined();

        const appended = withTemplateRow([source], draft);
        expect(appended).toEqual([source, draft]);
        const replaced = withTemplateRow(appended, { ...draft, name: "Renamed" });
        expect(replaced).toHaveLength(2);
        expect(replaced[1]?.name).toBe("Renamed");
    });

    it("keeps context components on the same request-template revision", () => {
        const source = {
            ...template("with-components", 1, "published", "Composite"),
            components: [{ type: "system_prompt", enabled: true }],
        };
        const rows = parseTemplateRows({ templates: JSON.stringify([source]) }, "user");
        expect(rows[0]?.components).toEqual(source.components);

        const draft = createTemplateDraft({
            source: rows[0]!,
            name: "Composite copy",
            description: "",
            bodySource: source.bodySource,
            status: "draft",
        });
        expect(draft.components).toEqual(source.components);
    });
});
