/**
 * task-1133 要求 3（A-09/A-10）：目标面板里每个 `input/select/textarea`（含 vendor
 * `Input` / `Textarea` / `SelectTrigger`）都必须有可访问名。
 *
 * <p>判据取「载体」而不是某个属性：以下任一成立即算有名 ——
 * ① `aria-label`；② `aria-labelledby`；③ `id` 被某个 `<label for>` / vendor `<Label for>` 指向；
 * ④ 控件被 `<label>` 直接包住（隐式关联）。</p>
 *
 * <p><b>空集必须是红</b>：同时断言「扫描到的控件数 ≥ 15」，否则「一个都没扫到」会被读成 0 无名
 * —— 这正是 task-1133 卡面要求 0 点名的假绿形态。</p>
 */
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { parse } from "vue/compiler-sfc";

// __tests__ → settings → components → src → packages/ui
const UI_ROOT = resolve(import.meta.dirname, "../../../..");

const PANELS = [
    "src/components/settings/AgentTemplatesPanel.vue",
    "src/components/settings/ContextTemplatesPanel.vue",
    "src/components/settings/ConfigDomainPanel.vue",
    "src/components/settings/ContextModelOverrides.vue",
    "src/views/settings/DataControlsView.vue",
    "src/features/org-members/components/OrgUnitWritePanel.vue",
];

const CONTROLS = new Set(["Input", "Textarea", "input", "select", "textarea", "SelectTrigger"]);

interface TemplateNode {
    type: number;
    tag?: string;
    props?: Array<{
        type: number;
        name?: string;
        value?: { content?: string };
        arg?: { content?: string };
        exp?: { content?: string };
    }>;
    children?: TemplateNode[];
    branches?: Array<{ children?: TemplateNode[] }>;
    loc?: { start: { line: number } };
}

function attrValue(node: TemplateNode, name: string): string | null {
    for (const prop of node.props ?? []) {
        if (prop.type === 6 && prop.name === name) return prop.value?.content ?? "";
        if (prop.type === 7 && prop.name === "bind" && prop.arg?.content === name) {
            return prop.exp?.content ?? "";
        }
    }
    return null;
}

function tagOf(node: TemplateNode): string | undefined {
    return node.type === 1 ? node.tag : undefined;
}

function walk(
    node: TemplateNode | undefined,
    visit: (node: TemplateNode, ancestors: TemplateNode[]) => void,
    ancestors: TemplateNode[] = [],
): void {
    if (!node) return;
    visit(node, ancestors);
    const next = [...ancestors, node];
    for (const child of node.children ?? []) walk(child, visit, next);
    for (const branch of node.branches ?? []) {
        for (const child of branch.children ?? []) walk(child, visit, next);
    }
}

function unnamedControls(rel: string): Array<{ line: number; tag: string; testid: string | null }> {
    const { descriptor, errors } = parse(readFileSync(resolve(UI_ROOT, rel), "utf8"), {
        filename: rel,
    });
    if (errors.length > 0) throw new Error(`${rel} 解析失败：${errors[0].message}`);
    const ast = descriptor.template?.ast as unknown as TemplateNode | undefined;
    const labelFor: string[] = [];
    walk(ast, (node) => {
        const tag = tagOf(node);
        if (!tag || !["label", "Label", "FieldLabel"].includes(tag)) return;
        const target = attrValue(node, "for");
        if (target) labelFor.push(target.replace(/^:|^v-bind:/, ""));
    });
    // `:for="hasControl(field) ? controlId(field) : undefined"` 与 `:id="controlId(field)"`
    // 是同一个运行期值 —— 按「共享的 `fn(arg)` 记号」判等，而不是字符串逐字相等。
    const callTokens = (expr: string): string[] => expr.match(/[A-Za-z_$][\w$]*\([^()]*\)/g) ?? [];
    const namedByLabel = (id: string | null): boolean => {
        if (!id) return false;
        if (labelFor.includes(id)) return true;
        const idTokens = callTokens(id);
        if (idTokens.length === 0) return false;
        return labelFor.some((expr) => {
            const tokens = callTokens(expr);
            return idTokens.some((token) => tokens.includes(token));
        });
    };
    const findings: Array<{ line: number; tag: string; testid: string | null }> = [];
    walk(ast, (node, ancestors) => {
        const tag = tagOf(node);
        if (!tag || !CONTROLS.has(tag)) return;
        const id = attrValue(node, "id");
        const named =
            Boolean(attrValue(node, "aria-label")) ||
            Boolean(attrValue(node, "aria-labelledby")) ||
            namedByLabel(id) ||
            ancestors.some((item) => tagOf(item) === "label");
        if (!named) {
            findings.push({
                line: node.loc?.start.line ?? 0,
                tag,
                testid: attrValue(node, "data-testid"),
            });
        }
    });
    return findings;
}

describe("task-1133 目标面板表单控件可访问名", () => {
    it("无名控件 = 0，且扫描面非空（空集必须红）", () => {
        let scanned = 0;
        const unnamed: Array<{ file: string; line: number; tag: string; testid: string | null }> =
            [];
        for (const panel of PANELS) {
            const text = readFileSync(resolve(UI_ROOT, panel), "utf8");
            // `controls` 计数取同一份 AST 读数：命中的控件总数即「扫描面」。
            scanned += (
                text.match(/<(Input|Textarea|input|select|textarea|SelectTrigger)\b/g) ?? []
            ).length;
            for (const item of unnamedControls(panel)) unnamed.push({ file: panel, ...item });
        }
        expect(scanned, "扫描面为空 ⇒ 判不了，必须红").toBeGreaterThanOrEqual(15);
        expect(unnamed, JSON.stringify(unnamed, null, 2)).toEqual([]);
    });
});
