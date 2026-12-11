/**
 * task-2187：审批「参数预览」的可读投影。
 *
 * <p>CP 把参数序列化成 `{"tool":…,"arguments":{…}}` 文本（`ApprovalService.gateDetailsPreview`）。
 * 直接渲染这段文本会把 `cwd:null`、`rootId:null`、`cwd:"."` 这类线协议字面量当成业务语义。
 * 这里只做**展示层**解析：结构化参数 → 一行一个键值；无法解析 → 原样文本（不改协议、不改审批）。</p>
 *
 * <p>取值为空时区分三种语义：`cwd="."` = 工作区根；`cwd`/`rootId` 为空 = 未指定；
 * 其余键的空值也只是「未指定」，绝不把 `null` 放进可读区。</p>
 */

export type ApprovalDetailValueKind = "value" | "unspecified" | "workspaceRoot";

export interface ApprovalDetailRow {
    key: string;
    kind: ApprovalDetailValueKind;
    /** 原始标量值；`unspecified` / `workspaceRoot` 时为空串，文案由组件按 i18n 取。 */
    value: string;
}

export interface ApprovalDetailsPresentation {
    /** 可读行；空数组表示无法结构化，调用方回退到原始文本。 */
    rows: ApprovalDetailRow[];
    /** 原文始终保留，作为可展开的技术详情。 */
    raw: string;
}

const ROOT_KEYS = new Set(["rootId", "root_id"]);
const TARGET_KEYS = [
    "path",
    "file",
    "filePath",
    "file_path",
    "target",
    "url",
    "uri",
    "resource",
    "command",
    "query",
] as const;

function scalarText(value: unknown): string {
    if (typeof value === "string") return value;
    if (typeof value === "number" || typeof value === "boolean") return String(value);
    return "";
}

function rowFor(key: string, value: unknown): ApprovalDetailRow | null {
    if (value === undefined) return null;
    if (value === null || value === "") {
        return { key, kind: "unspecified", value: "" };
    }
    if (key === "cwd") {
        const text = scalarText(value);
        if (text === "." || text === "./" || text === ".\\") {
            return { key, kind: "workspaceRoot", value: "" };
        }
    }
    if (ROOT_KEYS.has(key) && scalarText(value) === "") {
        return { key, kind: "unspecified", value: "" };
    }
    // Nested objects/arrays stay in the expandable raw detail; the readable block only shows
    // scalars so no JSON literal ever sits in the user-facing rows.
    if (typeof value === "object") return null;
    return { key, kind: "value", value: scalarText(value) };
}

export function presentApprovalDetails(details = ""): ApprovalDetailsPresentation {
    const raw = details ?? "";
    if (raw.trim() === "") return { rows: [], raw };
    let parsed: unknown;
    try {
        parsed = JSON.parse(raw);
    } catch {
        return { rows: [], raw };
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return { rows: [], raw };
    }
    const argumentsNode = (parsed as Record<string, unknown>).arguments;
    const source =
        argumentsNode && typeof argumentsNode === "object" && !Array.isArray(argumentsNode)
            ? (argumentsNode as Record<string, unknown>)
            : (parsed as Record<string, unknown>);
    const rows: ApprovalDetailRow[] = [];
    for (const [key, value] of Object.entries(source)) {
        const row = rowFor(key, value);
        if (row) rows.push(row);
    }
    return { rows, raw };
}

/**
 * task-2283: one readable first-screen target. This is deliberately a narrow projection of
 * well-known argument keys, never a JSON dump. Unknown shapes return an empty string so the
 * caller can render an explicit "not provided" placeholder instead of hiding the column.
 */
export function presentApprovalTarget(details = ""): string {
    const raw = details ?? "";
    if (raw.trim() !== "") {
        try {
            const parsed: unknown = JSON.parse(raw);
            if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
                const record = parsed as Record<string, unknown>;
                const argumentsNode = record.arguments;
                const source =
                    argumentsNode &&
                    typeof argumentsNode === "object" &&
                    !Array.isArray(argumentsNode)
                        ? (argumentsNode as Record<string, unknown>)
                        : record;
                for (const key of TARGET_KEYS) {
                    const text = scalarText(source[key]).trim();
                    if (text) return text;
                }
                return "";
            }
            const scalar = scalarText(parsed).trim();
            if (scalar) return scalar;
        } catch {
            // A plain-text preview is itself the target; malformed JSON-looking text stays in
            // the technical fold and the first screen shows the explicit placeholder.
            const text = raw.trim();
            return text.startsWith("{") || text.startsWith("[") ? "" : text;
        }
    }
    return "";
}
