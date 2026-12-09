import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { buildCatalog, renderCatalogModule } from "../generate-component-catalog.mjs";

function fixture() {
    const root = mkdtempSync(join(tmpdir(), "xh-component-catalog-"));
    const src = join(root, "src");
    mkdirSync(join(src, "components", "ui", "button"), { recursive: true });
    mkdirSync(join(src, "components", "ui", "alert"), { recursive: true });
    mkdirSync(join(src, "features"), { recursive: true });
    writeFileSync(
        join(src, "components", "ui", "button", "Button.vue"),
        "<template><button /></template>\n",
    );
    writeFileSync(
        join(src, "components", "ui", "button", "index.ts"),
        'export { default as Button } from "./Button.vue";\n',
    );
    writeFileSync(
        join(src, "components", "ui", "alert", "Alert.vue"),
        "<template><div /></template>\n",
    );
    writeFileSync(
        join(src, "components", "ui", "alert", "AlertTitle.vue"),
        "<template><div /></template>\n",
    );
    writeFileSync(
        join(src, "components", "ui", "alert", "index.ts"),
        [
            'export { default as Alert } from "./Alert.vue";',
            'export { default as AlertTitle } from "./AlertTitle.vue";',
            "",
        ].join("\n"),
    );
    mkdirSync(join(src, "components", "ui", "input"), { recursive: true });
    writeFileSync(
        join(src, "components", "ui", "input", "Input.vue"),
        "<template><input /></template>\n",
    );
    writeFileSync(
        join(src, "components", "ui", "input", "index.ts"),
        'export { default as Input } from "./Input.vue";\n',
    );
    mkdirSync(join(src, "components", "ui", "sheet"), { recursive: true });
    writeFileSync(
        join(src, "components", "ui", "sheet", "SheetOverlay.vue"),
        "<template><div /></template>\n",
    );
    writeFileSync(
        join(src, "components", "ui", "sheet", "index.ts"),
        'export { default as Sheet } from "./Sheet.vue";\n',
    );
    writeFileSync(
        join(src, "components", "ui", "sheet", "Sheet.vue"),
        "<template><div /></template>\n",
    );
    writeFileSync(
        join(src, "features", "Demo.vue"),
        '<script setup lang="ts">import { Button } from "@/components/ui/button";</script>\n' +
            "<template><Button>Save</Button></template>\n",
    );
    return src;
}

test("buildCatalog derives names, categories, usage and preview flags", () => {
    const catalog = buildCatalog({ srcRoot: fixture() });
    assert.equal(catalog.summary.categories, 4);
    assert.equal(catalog.summary.components, 6);
    assert.deepEqual(
        catalog.categories.map((category) => category.id),
        ["alert", "button", "input", "sheet"],
    );
    assert.deepEqual(
        catalog.categories.map((category) => category.descriptionKey),
        [
            "catalog.descriptions.alert",
            "catalog.descriptions.button",
            "catalog.descriptions.input",
            "catalog.descriptions.sheet",
        ],
    );
    const button = catalog.categories.find((category) => category.id === "button").components[0];
    assert.equal(button.name, "Button");
    assert.ok(button.usageCount >= 1);
    assert.deepEqual(button.usedBy, ["features/Demo.vue"]);
    assert.equal(button.indexed, true);
    assert.deepEqual(button.nativeControls, ["button"]);
    assert.equal(button.status, "bare-control");
    assert.equal(button.hasLivePreview, true);
});

test("buildCatalog marks indexed native controls and unexported files", () => {
    const catalog = buildCatalog({ srcRoot: fixture() });
    assert.deepEqual(catalog.summary.statuses, {
        canonical: 4,
        "bare-control": 1,
        "not-indexed": 1,
    });

    const input = catalog.categories.find((category) => category.id === "input").components[0];
    assert.equal(input.indexed, true);
    assert.deepEqual(input.nativeControls, ["input"]);
    assert.equal(input.status, "canonical");

    const sheetOverlay = catalog.categories
        .find((category) => category.id === "sheet")
        .components.find((component) => component.name === "SheetOverlay");
    assert.equal(sheetOverlay.indexed, false);
    assert.equal(sheetOverlay.status, "not-indexed");
});

test("renderCatalogModule is deterministic and typed", () => {
    const srcRoot = fixture();
    const rendered = renderCatalogModule(buildCatalog({ srcRoot }));
    assert.match(rendered, /export const COMPONENT_CATALOG: ComponentCatalog/);
    assert.match(rendered, /schema: "xh-ui-component-catalog-v2"/);
    assert.equal(rendered, renderCatalogModule(buildCatalog({ srcRoot })));
});
