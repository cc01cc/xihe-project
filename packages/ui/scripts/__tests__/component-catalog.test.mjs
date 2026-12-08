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
    writeFileSync(
        join(src, "features", "Demo.vue"),
        '<script setup lang="ts">import { Button } from "@/components/ui/button";</script>\n' +
            "<template><Button>Save</Button></template>\n",
    );
    return src;
}

test("buildCatalog derives names, categories, usage and preview flags", () => {
    const catalog = buildCatalog({ srcRoot: fixture() });
    assert.equal(catalog.summary.categories, 2);
    assert.equal(catalog.summary.components, 3);
    assert.deepEqual(
        catalog.categories.map((category) => category.id),
        ["alert", "button"],
    );
    const button = catalog.categories[1].components[0];
    assert.equal(button.name, "Button");
    assert.ok(button.usageCount >= 1);
    assert.deepEqual(button.usedBy, ["features/Demo.vue"]);
    assert.equal(button.hasLivePreview, true);
});

test("renderCatalogModule is deterministic and typed", () => {
    const srcRoot = fixture();
    const rendered = renderCatalogModule(buildCatalog({ srcRoot }));
    assert.match(rendered, /export const COMPONENT_CATALOG: ComponentCatalog/);
    assert.match(rendered, /schema: "xh-ui-component-catalog-v1"/);
    assert.equal(rendered, renderCatalogModule(buildCatalog({ srcRoot })));
});
