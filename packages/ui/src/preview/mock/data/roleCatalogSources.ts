import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";

/** CP 的 policy 包相对检出根的路径（UI 与 CP 是 packages/ 下的兄弟包）。 */
export const CP_POLICY_RELATIVE = "control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy";

export const CP_POLICY_FILE = {
    toolFace: "ToolFaceRegistry.java",
    atomCatalog: "PermissionAtomCatalog.java",
    permissionCatalogData: "PermissionCatalogData.java",
    atomLabels: "PermissionAtomLabels.java",
    systemPresets: "SystemGrantPresetCatalog.java",
    accessScope: "AccessScope.java",
} as const;

export type CpSourceFile = (typeof CP_POLICY_FILE)[keyof typeof CP_POLICY_FILE];

/** 与 openapi `components.schemas.RoleAtomView` 逐字段对齐；displayName 恒非空。 */
export interface MockRoleAtomView {
    name: string;
    scopeClass: "instance" | "both";
    capability: boolean;
    resource: string;
    displayName: string;
    agentPrincipalForbidden: boolean;
}

/** openapi `components.schemas.RoleDefaultGrantView`：required roleName / displayName / atoms。 */
export interface MockRoleDefaultGrantView {
    roleName: string;
    displayName: string;
    description: string | null;
    atoms: string[];
}

/** openapi `components.schemas.RoleCatalogView`：required atoms / scopes / defaultGrants。 */
export interface MockRoleCatalogView {
    atoms: MockRoleAtomView[];
    scopes: string[];
    defaultGrants: MockRoleDefaultGrantView[];
}

/**
 * 定位 CP 的 policy 目录。两种 cwd 都认（cwd = packages/ui 的 pnpm 脚本、cwd = 仓根的 mise run），
 * 都没有就抛 —— 派生门读不到源码时必须是「门在这里断了」，不是静默空表。
 */
export function cpPolicyDir(): string {
    const candidates = [
        resolve(process.cwd(), "..", CP_POLICY_RELATIVE),
        resolve(process.cwd(), "packages", CP_POLICY_RELATIVE),
    ];
    for (const candidate of candidates) {
        if (existsSync(resolve(candidate, CP_POLICY_FILE.toolFace))) return candidate;
    }
    throw new Error(
        "task-84 夹具需要 CP 源码做派生：未找到 " +
            candidates.join(" | ") +
            " 里的 " +
            CP_POLICY_FILE.toolFace +
            "。预览 mock 假定 UI 与 control-plane 在同一检出（同 packages/）；" +
            "只用 ui 单体检出时本夹具无法派生（不要改成回退手抄表）。",
    );
}

export function readCpFile(dir: string, file: CpSourceFile): string {
    const full = resolve(dir, file);
    if (!existsSync(full)) {
        throw new Error("task-84 夹具需要 CP 源码，但该文件不存在：" + full);
    }
    return readFileSync(full, "utf8");
}

/** 去行注释：正文注释里到处写原子名，留着会把「在集合里」变成空话。 */
export function withoutLineComments(source: string): string {
    // 用 replace + /g 而不是 replaceAll：本包 tsconfig 的 lib 是 ES2020（没有 replaceAll）。
    return source.replace(/\/\/[^\n]*/g, "");
}

/** 去块注释：Javadoc 里同样写满原子名与计数（Action atoms (40)），判据只能认代码。 */
export function withoutBlockComments(source: string): string {
    return source.replace(/\/\*[\s\S]*?\*\//g, "");
}

/** 只认这一种声明形态：`public static final String ACTION_X = "VALUE"` ⇒ ACTION_X → VALUE。 */
export function declaredConstants(source: string): Map<string, string> {
    const table = new Map<string, string>();
    for (const hit of source.matchAll(/public static final String ([A-Z0-9_]+) = "([^"]+)";/g)) {
        table.set(hit[1], hit[2]);
    }
    return table;
}

/** 从 marker 之后第一个左括号起取配平的括号体。 */
export function parenBodyAfter(source: string, marker: string): string {
    const at = source.indexOf(marker);
    if (at < 0) {
        throw new Error(
            "task-84 派生失败：CP 源码里找不到 [" +
                marker +
                "]（CP 改结构了，派生与判据要同批改）。",
        );
    }
    const open = source.indexOf("(", at);
    if (open < 0) {
        throw new Error("task-84 派生失败：[" + marker + "] 后面没有括号体。");
    }
    let depth = 0;
    for (let index = open; index < source.length; index += 1) {
        const char = source[index];
        if (char === "(") depth += 1;
        else if (char === ")") {
            depth -= 1;
            if (depth === 0) return source.slice(open + 1, index);
        }
    }
    throw new Error("task-84 派生失败：[" + marker + "] 的括号不配平。");
}

/** 括号体里引用的常量名 ⇒ 声明值。不认识的大写标识符（局部变量、方法名）跳过。 */
export function constantValues(body: string, table: Map<string, string>): string[] {
    const values: string[] = [];
    const pattern =
        /(?:ToolFaceRegistry\.|PermissionAtomCatalog\.|SystemGrantPresetCatalog\.)?([A-Z][A-Z0-9_]*)/g;
    for (const hit of body.matchAll(pattern)) {
        const value = table.get(hit[1]);
        if (value !== undefined) values.push(value);
    }
    return values;
}

/** 声明值 ⇒ 常量名（反向表，供标签表按常量名对位；CP 里值唯一）。 */
export function constantNamesByValue(table: Map<string, string>): Map<string, string> {
    const reverse = new Map<string, string>();
    for (const [name, value] of table) if (!reverse.has(value)) reverse.set(value, name);
    return reverse;
}

/** 标签表：put(labels, REF, 中文, 英文) ⇒ 常量名 → 双语。 */
export function atomLabels(source: string): Map<string, { zh: string; en: string }> {
    const labels = new Map<string, { zh: string; en: string }>();
    const pattern =
        /put\(\s*labels\s*,\s*(?:ToolFaceRegistry\.|PermissionAtomCatalog\.)?([A-Z0-9_]+)\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*\)/g;
    for (const hit of source.matchAll(pattern)) {
        labels.set(hit[1], { zh: unescapeJavaString(hit[2]), en: unescapeJavaString(hit[3]) });
    }
    return labels;
}

export function unescapeJavaString(raw: string): string {
    return raw.replace(/\\"/g, '"').replace(/\\\\/g, "\\");
}

export interface CpSources {
    /** 去注释后的 ToolFaceRegistry 源码。 */
    toolFace: string;
    /** 去注释后的 PermissionAtomCatalog 源码（原子顺序 / scope_class / 禁用集）。 */
    atomCatalog: string;
    /** 去注释后的 PermissionCatalogData 源码（scope、禁用集与默认授权种子真源）。 */
    permissionCatalogData: string;
    /** 去注释后的 SystemGrantPresetCatalog 源码（defaultGrants 的来源）。 */
    systemPresets: string;
    labels: Map<string, { zh: string; en: string }>;
    /** AccessScope 的两个 scope 类型（instance / workspace）。 */
    scopes: string[];
    constants: Map<string, string>;
}

export function loadCpSources(dir = cpPolicyDir()): CpSources {
    const toolFace = withoutLineComments(readCpFile(dir, CP_POLICY_FILE.toolFace));
    const atomCatalog = withoutBlockComments(
        withoutLineComments(readCpFile(dir, CP_POLICY_FILE.atomCatalog)),
    );
    const labelsSource = withoutBlockComments(
        withoutLineComments(readCpFile(dir, CP_POLICY_FILE.atomLabels)),
    );
    const systemPresets = withoutBlockComments(
        withoutLineComments(readCpFile(dir, CP_POLICY_FILE.systemPresets)),
    );
    const permissionCatalogData = withoutBlockComments(
        withoutLineComments(readCpFile(dir, CP_POLICY_FILE.permissionCatalogData)),
    );
    const scopesSource = withoutBlockComments(
        withoutLineComments(readCpFile(dir, CP_POLICY_FILE.accessScope)),
    );
    const constants = new Map<string, string>([
        ...declaredConstants(toolFace),
        ...declaredConstants(atomCatalog),
        ...declaredConstants(permissionCatalogData),
        ...declaredConstants(systemPresets),
        // AccessScope 的 `INSTANCE` / `WORKSPACE` 常量是 scopes 的来源（值是小写枚举原值）。
        ...declaredConstants(scopesSource),
    ]);
    const scopes = [constants.get("INSTANCE"), constants.get("WORKSPACE")].filter(
        (value): value is string => typeof value === "string",
    );
    if (scopes.length !== 2) {
        throw new Error(
            "task-84 派生失败：AccessScope 的 INSTANCE / WORKSPACE 常量读不到（scopes 要两个值）。",
        );
    }
    if (!scopesSource.includes(constants.get("INSTANCE") ?? "\u0000")) {
        throw new Error("task-84 派生失败：AccessScope 源码里没有 INSTANCE 的声明值。");
    }
    return {
        toolFace,
        atomCatalog,
        permissionCatalogData,
        systemPresets,
        labels: atomLabels(labelsSource),
        scopes,
        constants,
    };
}

export interface CpVocabulary {
    actionAtoms: string[];
    capabilityAtoms: string[];
    instanceOnly: Set<string>;
    agentForbidden: Set<string>;
}

/** CP 的原子顺序与分类（顺序读 catalog，scope/禁用集读 data 真源）。 */
export function atomVocabulary(sources: CpSources): CpVocabulary {
    return {
        actionAtoms: constantValues(
            parenBodyAfter(sources.permissionCatalogData, "ACTION_ATOM_NAMES = List.of"),
            sources.constants,
        ),
        capabilityAtoms: constantValues(
            parenBodyAfter(sources.permissionCatalogData, "CAPABILITY_ATOM_NAMES = List.of"),
            sources.constants,
        ),
        instanceOnly: new Set(
            constantValues(
                parenBodyAfter(sources.permissionCatalogData, "INSTANCE_ONLY_ATOMS = Set.of"),
                sources.constants,
            ),
        ),
        agentForbidden: new Set(
            constantValues(
                parenBodyAfter(sources.permissionCatalogData, "AGENT_FORBIDDEN_ATOMS = Set.of"),
                sources.constants,
            ),
        ),
    };
}

/**
 * displayName：CP 的 PermissionAtomLabels.label() 对未登记原子回退**原子名本身**
 * （`label()` 查不到时的 return，以及类注释里的「unknown atoms fall back to the atom name」），
 * 这里照该语义 —— 不另建一份「必须登记的原子」清单。
 */
export function atomDisplayName(sources: CpSources, atomName: string, locale: string): string {
    const constant = constantNamesByValue(sources.constants).get(atomName);
    const byLocale = constant ? sources.labels.get(constant) : undefined;
    if (!byLocale) return atomName;
    return locale.trim().toLowerCase().startsWith("en") ? byLocale.en : byLocale.zh;
}

/** AtomRef.wildcard 的 resource 规则（`PermissionAtomCatalog.actionResource()` 委派
 *  `ResourceNamespaces.canonicalResourceFor()`；credential 族常量见 `CREDENTIAL_RESOURCE_WILDCARD`）。 */
export function canonicalResource(sources: CpSources, atomName: string): string {
    const credentialPrefix = sources.constants.get("CREDENTIAL_ACTION_PREFIX") ?? "credential_";
    const credentialWildcard =
        sources.constants.get("CREDENTIAL_RESOURCE_WILDCARD") ?? "credential:*";
    const wildcard = sources.constants.get("WILDCARD") ?? "*";
    return atomName.startsWith(credentialPrefix) ? credentialWildcard : wildcard;
}

/** 一条 PresetSeed 的原子表达式 ⇒ 原子名（展开 BASE_ATOMS / USER_DEFAULT_ATOMS / CREDENTIAL_ATOMS / superAdminAtoms()）。 */
export function expandSeedAtoms(opts: {
    expression: string;
    sources: CpSources;
    bodies: Map<string, string>;
    vocabulary: CpVocabulary;
}): string[] {
    const { expression, sources, bodies, vocabulary } = opts;
    let text = expression;
    for (let round = 0; round < 8; round += 1) {
        const before = text;
        for (const [name, body] of bodies) {
            text = text.replace(new RegExp(String.raw`\b${name}\b`, "g"), () => body);
        }
        if (text === before) break;
    }
    const names: string[] = [];
    const pattern =
        /superAdminAtoms\(\)|(?:AtomRef\.)?wildcard\(\s*(?:ToolFaceRegistry\.|PermissionAtomCatalog\.)?([A-Za-z0-9_]+)\s*\)/g;
    for (const hit of text.matchAll(pattern)) {
        if (hit[0] === "superAdminAtoms()") {
            names.push(...vocabulary.actionAtoms, ...vocabulary.capabilityAtoms);
            continue;
        }
        const name = sources.constants.get(hit[1]);
        if (name === undefined) {
            throw new Error(
                "task-84 派生失败：RoleSeed 里的常量 [" + hit[1] + "] 解析不到声明值。",
            );
        }
        names.push(name);
    }
    // CP 侧是 stream().map(AtomRef::actionClass).distinct()
    // （GrantPresetAdminService 的 presets 组装处）⇒ 保序去重。
    return [...new Set(names)];
}

/** new PresetSeed(...) 的实参切分：只在顶层逗号处切，括号与字符串里的逗号不算。 */
export function splitTopLevelArguments(text: string): string[] {
    const parts: string[] = [];
    let depth = 0;
    let quoted = false;
    let current = "";
    for (let index = 0; index < text.length; index += 1) {
        const char = text[index];
        if (quoted) {
            current += char;
            if (char === "\\") {
                current += text[index + 1] ?? "";
                index += 1;
            } else if (char === '"') {
                quoted = false;
            }
            continue;
        }
        if (char === '"') {
            quoted = true;
            current += char;
        } else if (char === "(" || char === "{" || char === "[") {
            depth += 1;
            current += char;
        } else if (char === ")" || char === "}" || char === "]") {
            depth -= 1;
            current += char;
        } else if (char === "," && depth === 0) {
            parts.push(current.trim());
            current = "";
        } else {
            current += char;
        }
    }
    parts.push(current.trim());
    return parts;
}

/** Java 字符串字面量拼接（"a" + "b"）⇒ 结果。 */
export function stringLiteralValue(expression: string): string {
    return [...expression.matchAll(/"((?:[^"\\]|\\.)*)"/g)]
        .map((hit) => unescapeJavaString(hit[1]))
        .join("");
}

/** PermissionCatalogData 的种子常量（defaultGrants 的展开表）。 */
export function seedBodies(sources: CpSources): Map<string, string> {
    const table = new Map<string, string>();
    for (const marker of [
        "CREDENTIAL_ATOMS = ",
        "BASE_ATOMS = ",
        "AGENT_BASE_ATOMS = ",
        "USER_DEFAULT_ATOMS = ",
    ]) {
        table.set(marker.split(" = ")[0], parenBodyAfter(sources.permissionCatalogData, marker));
    }
    return table;
}

/** 括号配平取值（与 parenBodyAfter 同形，但按位置起算）。 */
export function parenBodyAt(source: string, from: number): { text: string; end: number } {
    const open = source.indexOf("(", from);
    let depth = 0;
    for (let index = open; index < source.length; index += 1) {
        if (source[index] === "(") depth += 1;
        else if (source[index] === ")") {
            depth -= 1;
            if (depth === 0) return { text: source.slice(open + 1, index), end: index };
        }
    }
    throw new Error("task-84 派生失败：括号不配平。");
}

export function defaultGrants(
    sources: CpSources,
    vocabulary: CpVocabulary,
): MockRoleDefaultGrantView[] {
    const body = parenBodyAfter(sources.permissionCatalogData, "SEEDS = List.of");
    const bodies = seedBodies(sources);
    const grants: MockRoleDefaultGrantView[] = [];
    for (const hit of body.matchAll(/new (?:SystemGrantPresetCatalog\.)?PresetSeed\(/g)) {
        const args = splitTopLevelArguments(parenBodyAt(body, (hit.index ?? 0) + 1).text);
        const nameParts = (args[1] ?? "").split(".");
        const roleName = sources.constants.get(nameParts[nameParts.length - 1] ?? "") ?? undefined;
        if (roleName === undefined) {
            throw new Error(
                "task-84 派生失败：PresetSeed 的 name 实参 [" +
                    (args[1] ?? "") +
                    "] 解析不到声明值。",
            );
        }
        const description = stringLiteralValue(args[3] ?? "");
        grants.push({
            roleName,
            displayName: stringLiteralValue(args[2] ?? ""),
            description: description.length > 0 ? description : null,
            atoms: expandSeedAtoms({ expression: args[4] ?? "", sources, bodies, vocabulary }),
        });
    }
    if (grants.length === 0) {
        throw new Error("task-84 派生失败：presetSeeds() 里一条 PresetSeed 都没解析出来。");
    }
    return grants;
}
