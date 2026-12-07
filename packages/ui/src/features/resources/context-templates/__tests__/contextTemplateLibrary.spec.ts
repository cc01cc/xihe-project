import { describe, expect, it } from "vitest";
import {
    bindingCountsByFamily,
    bindingsForFamily,
    bindingsForRevision,
    buildContextTemplateFamilies,
    collectContextTemplateBindings,
    parseContextTemplateLayer,
} from "../contextTemplateLibrary";

const TEMPLATE_ID = "11111111-1111-4111-8111-111111111111";
const COMPONENT_ID = "22222222-2222-4222-8222-222222222222";
const USER_TEMPLATE_ID = "33333333-3333-4333-8333-333333333333";

function revision(version: number, name = `Template v${version}`) {
    return {
        id: TEMPLATE_ID,
        version,
        name,
        description: `${name} description`,
        document: "{{component:" + COMPONENT_ID + "}}",
        components: [
            {
                instanceId: COMPONENT_ID,
                type: "system_prompt",
                enabled: true,
                config: { source: "system", includeAgentPrompt: true },
            },
        ],
    };
}

describe("contextTemplateLibrary", () => {
    it("groups immutable revisions by layer and id", () => {
        const instance = parseContextTemplateLayer(
            {
                templates: JSON.stringify([revision(1), revision(2, "Default v2")]),
                defaultTemplate: JSON.stringify({
                    layer: "instance",
                    templateId: TEMPLATE_ID,
                    version: 2,
                }),
            },
            "instance",
        );
        const user = parseContextTemplateLayer(
            {
                templates: JSON.stringify([
                    {
                        ...revision(1, "Mine"),
                        id: USER_TEMPLATE_ID,
                    },
                ]),
                userDefault: JSON.stringify({
                    layer: "user",
                    templateId: USER_TEMPLATE_ID,
                    version: 1,
                }),
                providerModelDefaults: JSON.stringify([
                    {
                        provider: "openai",
                        model: "gpt-5",
                        templateId: USER_TEMPLATE_ID,
                        version: 1,
                    },
                ]),
            },
            "user",
        );

        const families = buildContextTemplateFamilies([instance, user]);

        expect(families).toHaveLength(2);
        expect(families[0]).toMatchObject({ layer: "instance", id: TEMPLATE_ID });
        expect(families[0]?.revisions.map((row) => row.version)).toEqual([2, 1]);
        expect(families[1]).toMatchObject({ layer: "user", id: USER_TEMPLATE_ID });
    });

    it("keeps default bindings and visible session pins distinct without resolving precedence", () => {
        const instance = parseContextTemplateLayer(
            {
                templates: JSON.stringify([revision(1), revision(2)]),
                defaultTemplate: JSON.stringify({
                    layer: "instance",
                    templateId: TEMPLATE_ID,
                    version: 2,
                }),
            },
            "instance",
        );
        const user = parseContextTemplateLayer(
            {
                templates: JSON.stringify([
                    {
                        ...revision(1, "Mine"),
                        id: USER_TEMPLATE_ID,
                    },
                ]),
                userDefault: JSON.stringify({
                    layer: "user",
                    templateId: USER_TEMPLATE_ID,
                    version: 1,
                }),
                providerModelDefaults: JSON.stringify([
                    {
                        provider: "openai",
                        model: "gpt-5",
                        templateId: USER_TEMPLATE_ID,
                        version: 1,
                    },
                ]),
            },
            "user",
        );
        const families = buildContextTemplateFamilies([instance, user]);
        const bindings = collectContextTemplateBindings(
            [instance, user],
            [
                {
                    id: "session-1",
                    title: "Pinned chat",
                    layer: "instance",
                    templateId: TEMPLATE_ID,
                    version: 1,
                },
            ],
        );

        const instanceFamily = families[0]!;
        expect(
            bindingsForRevision(bindings, instanceFamily.revisions[0]!).map((item) => item.kind),
        ).toEqual(["instance-default"]);
        expect(
            bindingsForRevision(bindings, instanceFamily.revisions[1]!).map((item) => item.kind),
        ).toEqual(["session-pin"]);
        expect(bindingsForFamily(bindings, instanceFamily)).toHaveLength(2);
        expect(bindingCountsByFamily(bindings).get(`instance:${TEMPLATE_ID}`)).toBe(2);
        expect(
            bindings.some(
                (item) =>
                    item.kind === "provider-model-default" &&
                    item.provider === "openai" &&
                    item.model === "gpt-5",
            ),
        ).toBe(true);
    });

    it("reports malformed rows instead of inventing a template", () => {
        const parsed = parseContextTemplateLayer(
            {
                templates: JSON.stringify([{ id: "", version: 1 }, { id: TEMPLATE_ID }]),
                providerModelDefaults: "not-json",
            },
            "user",
        );

        expect(parsed.rows).toEqual([]);
        expect(parsed.issues).toHaveLength(3);
        expect(parsed.issues.join("\n")).toContain("valid id/version");
        expect(parsed.issues.join("\n")).toContain("not valid JSON");
    });
});
