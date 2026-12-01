/**
 * Read the effective light/dark token text for the product's default shadcn scheme.
 *
 * Why not keep another color table in each spec: the default scheme is a single product
 * constant (`DEFAULT_COLOR_SCHEME`) and the palette is a CSS source file. A spec-local
 * copy silently drifts whenever the default flips (task-1462 / `ecd2dd406`), and the
 * resulting failure is indistinguishable from a real color regression. Parse the same
 * source the browser consumes, and only expand the local `var(--token)` form.
 */
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
    COLOR_SCHEME_ATTRIBUTE,
    DEFAULT_COLOR_SCHEME,
    type ColorScheme,
} from "../../../src/lib/colorScheme";

export interface SchemeTokenSet {
    scheme: ColorScheme;
    light: Record<string, string>;
    dark: Record<string, string>;
}

/** `color-shadcn-<scheme>.css`, parsed without a second CSS parser dependency. */
const THEME_DIR = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    "../../../src/styles/themes",
);

function stripComments(source: string): string {
    return source.replace(/\/\*[\s\S]*?\*\//g, "");
}

/** Collapse a declaration block's custom properties; later declarations win, as in CSS. */
function declarations(source: string): Record<string, string> {
    const decls: Record<string, string> = {};
    const declRe = /(--[\w-]+)\s*:\s*(.*?);/g;
    for (const match of stripComments(source).matchAll(declRe)) {
        decls[match[1]] = match[2].trim();
    }
    return decls;
}

function resolveChain(decls: Record<string, string>, name: string): string {
    let value = decls[name];
    if (value === undefined) throw new Error(`default scheme token missing: ${name}`);
    for (let depth = 0; depth < 8; depth += 1) {
        const match = /^var\(\s*(--[\w-]+)\s*\)$/.exec(value.trim());
        if (!match) return value.trim();
        value = decls[match[1]];
        if (value === undefined) throw new Error(`default scheme var chain broken: ${name}`);
    }
    throw new Error(`default scheme var chain too deep: ${name}`);
}

/**
 * `DEFAULT_COLOR_SCHEME` CSS has two relevant blocks:
 *   `html[data-xh-color="<scheme>"]` and `html[data-xh-color="<scheme>"].dark`.
 */
export function loadDefaultSchemeTokens(): SchemeTokenSet {
    const file = path.join(THEME_DIR, `color-shadcn-${DEFAULT_COLOR_SCHEME}.css`);
    const source = readFileSync(file, "utf8");
    const lightMatch =
        new RegExp(
            `html\\[${COLOR_SCHEME_ATTRIBUTE}="${DEFAULT_COLOR_SCHEME}"\\]\\s*\\{([\\s\\S]*?)\\}`,
        ).exec(source) ?? null;
    const darkMatch =
        new RegExp(
            `html\\[${COLOR_SCHEME_ATTRIBUTE}="${DEFAULT_COLOR_SCHEME}"\\]\\.dark\\s*\\{([\\s\\S]*?)\\}`,
        ).exec(source) ?? null;
    if (!lightMatch || !darkMatch) {
        throw new Error(`default scheme blocks missing: ${file}`);
    }
    const light = declarations(lightMatch[1]);
    const dark = declarations(darkMatch[1]);
    return {
        scheme: DEFAULT_COLOR_SCHEME,
        light: new Proxy(light, {
            get: (target, prop: string) => resolveChain(target, prop),
        }),
        dark: new Proxy(dark, {
            get: (target, prop: string) => resolveChain(target, prop),
        }),
    };
}
