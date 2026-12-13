/**
 * PLAN-0683 附件预览预算夹具：字节构造、psql 读写与文件请求观测。
 *
 * <p>由 `attachment-preview-budget.spec.ts` 拆分而来。
 */
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import path from "node:path";
import { expect, type Page, type Request, type Response } from "@playwright/test";
import { type JourneyContext } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";
// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
/**
 * 附件预览三态预算 E5/E6 真栈 spec（**A 路线**：真上传 + fixture-only 换字节）。
 *
 * 定位：只补「真链路证据」，不新增产品能力。断言面严格限定在 PLAN design/verify 的三态口径：
 *   E6 未打开态 —— 不交互就没有附件内容请求；附件位于首屏之外（初始视口上方，见下），
 *      滚动到图片缩略图进入视口后才出现内容请求（该请求在**本栈**上是 401，属已登记独立缺陷
 *      不属本 spec 判据，见 `BL443_NOTE`）。
 *   E5 预览态 —— 点开附件卡片只发**一次**受预算约束的 Range 请求（≤8 MiB），206 + Content-Range
 *      total 为真实文件长度；截断提示与「继续加载 / 下载原文件」双入口可见；点「继续」才发第二段
 *      Range（`bytes=<budget>-`），两段合并字节数恰好等于真实文件长度。
 *
 * fixture-only（路线 A，Lead 裁定；路线 C「把 multipart 限制注入 CP」被否决——那会改窗口窗口限制
 * 口径、污染证据）：
 *   1) 用**真实 UI 上传**一个 ~10 KiB 的文本附件 + 一个 1×1 PNG（真链路：POST /api/v1/sessions/
 *      {sid}/attachments + POST /api/v1/chat），拿到真实 fileId / messages.attachments。
 *   2) 再用 psql **同一条事务**把磁盘字节换成 12 MiB 样本、`files.size_bytes` 同步为 12582912、
 *      `messages.attachments` 里该附件的 `size` 同步为 12582912，并把该消息 `created_at` 前移
 *      120 分钟（只在它前面插填充消息，不动其它消息的 `chat_runs`/`session_participants` 语义）。
 *   3) 换字节后**三方核对**（磁盘 stat / files.size_bytes / messages.attachments.size）必须全部
 *      等于 12582912；任一不符 ⇒ 夹具失败并终止，绝不在坏夹具上跑 UI 断言。
 *   本文件因此携带 `// fixture-only:` 说明：产品实现与阈值一行未改（8 MiB 预算、CP clamp、
 *   UI 两次显式动作全部是既有实现）。
 *
 * E6 方向说明（Lead 要求写进证据）：会话默认滚动锚是底部（`default-scroll-position="last-anchor"`），
 * 因此「首屏之外」实现为**初始视口上方**；判据用「与初始视口的垂直距离 ≥ 2 × 滚动容器高度」，
 * 而不是「不可见」这种弱断言。方向是实现事实，不是判据放宽。
 *
 * 运行协议（窗口由 Lead 排期后执行；本文件自身不 boot 栈）：
 *   node scripts/e2e-host.mjs --persistent --llm-mode=mock
 *   XIHE_E2E_EXTERNAL_SERVER=1 XIHE_E2E_EXPECT_CP_COMMIT=<branch HEAD> \
 *   XIHE_EVIDENCE_DIR=<repo>/evidence pnpm exec playwright test \
 *     --config e2e/playwright.config.ts e2e/real/attachment-preview-budget.spec.ts --expect-tests=2
 *   XIHE_E2E_PG_CONTAINER/DATABASE/USER 来自 e2e-host runner 注入（容器名不许硬编码）。
 *   三连测：同一夹具连跑 3 次，结论一致才算可判定。
 */

// ---------------------------------------------------------------------------
// 常量：预算口径与夹具尺寸
// ---------------------------------------------------------------------------

/** 与 CP `ATTACHMENT_PREVIEW_BUDGET_BYTES` / UI `PREVIEW_BYTE_BUDGET` 同值（8 MiB）。 */
export const BUDGET_BYTES = 8 * 1024 * 1024; // 8388608
/** 夹具总字节：预算的 1.5 倍 ⇒ 前缀 8 MiB + 剩余 4 MiB，两段都能非空。 */
export const FIXTURE_BYTES = 12 * 1024 * 1024; // 12582912
export const REMAINDER_BYTES = FIXTURE_BYTES - BUDGET_BYTES; // 4194304
export const ORIGINAL_UPLOAD_TARGET_BYTES = 10 * 1024;
export const CSV_NAME = "plan0683-preview-budget.csv";
export const PNG_NAME = "plan0683-preview-thumb.png";
export const FILLER_MESSAGE_COUNT = 6;
export const FIXTURE_MESSAGE_AGE_MINUTES = 120;
export const FILLER_AGE_MINUTES = 110;
/** 1×1 PNG（67 B），缩略图走 `<img>` 懒加载，E6 用它观察「滚动才请求」。 */
export const PNG_1X1_BASE64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

/** 夹具文件头：换字节后原样保留，用来验算解码后的字符数（头部之后的字节全是 ASCII 换行文本）。 */
export const FIXTURE_HEADER_TEXT =
    "// fixture-only: PLAN-0683 A 路线 12 MiB 预览预算夹具（10 KiB 真上传后同事务换字节）\n";
export const FIXTURE_HEADER_BYTES = Buffer.byteLength(FIXTURE_HEADER_TEXT, "utf8");
export const EXPECTED_PREFIX_CHARS =
    FIXTURE_HEADER_TEXT.length + (BUDGET_BYTES - FIXTURE_HEADER_BYTES);
export const EXPECTED_TOTAL_CHARS =
    FIXTURE_HEADER_TEXT.length + (FIXTURE_BYTES - FIXTURE_HEADER_BYTES);

/** 已登记独立缺陷：裸 URL 的缩略图/下载在真栈上拿不到 Bearer，CP 返回 401。 */
export const BL443_NOTE = "该 401 属已登记独立缺陷 BL-443，不属 0683 判据";

export const PG = {
    container: process.env.XIHE_E2E_PG_CONTAINER ?? "",
    database: process.env.XIHE_E2E_PG_DATABASE ?? "",
    user: process.env.XIHE_E2E_PG_USER ?? "",
};
export const HAS_STACK = Boolean(
    PG.container && PG.database && PG.user && process.env.XIHE_FAKE_LLM_PORT,
);
export const SKIP_REASON =
    "需要隔离 host 栈（scripts/e2e-host.mjs --persistent --llm-mode=mock）：" +
    "XIHE_E2E_PG_CONTAINER / XIHE_E2E_PG_DATABASE / XIHE_E2E_PG_USER / XIHE_FAKE_LLM_PORT 缺一不可";
export const UI_URL = `http://localhost:${process.env.XIHE_UI_PORT || "12630"}`;

// ---------------------------------------------------------------------------
// 类型：线上记录 / 夹具 / 证据
// ---------------------------------------------------------------------------

export interface FileWireRecord {
    url: string;
    method: string;
    headers: Record<string, string>;
    status: number | null;
    responseHeaders: Record<string, string> | null;
}

export interface FixtureState {
    workspaceId: string;
    sessionId: string;
    messageId: string;
    branchId: string;
    csvFileId: string;
    pngFileId: string;
    originalUploadBytes: number;
    csvStoragePathFromDb: string;
    transactionSql: string;
    fillerMessageCount: number;
    messageCountAfterFixture: number;
    sizeBytesInFilesTable: number;
    sizeInMessagesJson: number;
    statBytesOnDisk: number;
}

export interface E6Record {
    observedAt: string;
    messageCount: number;
    initialScroll: { scrollTop: number; clientHeight: number; scrollHeight: number };
    bottomAnchorGapPx: number;
    fixtureDirection: "above" | "below";
    fixtureDistancePx: number;
    requiredDistancePx: number;
    observationWindowMs: number;
    initialFileRequests: Array<{ url: string; method: string; status: number | null }>;
    csvContentRequestsBeforeScroll: number;
    pngRequestsAfterScroll: Array<{ url: string; status: number | null; range: string | null }>;
    imageResponseStatus: number;
    bl443: string;
}

export interface E5Record {
    observedAt: string;
    budgetBytes: number;
    fixtureBytes: number;
    remainderBytes: number;
    initialCsvContentRequests: number;
    requests: Array<{
        method: string;
        range: string | null;
        status: number | null;
        contentRange: string | null;
        contentLength: string | null;
        acceptRanges: string | null;
        contentType: string | null;
    }>;
    prefixBodyBytes: number;
    remainderBodyBytes: number;
    /** 上面两个 body 字节数来自 CDP 文本通道（charset 膨胀），只作通道记录，不参与判定。 */
    bodyByteChannel: "cdp-text-lossy";
    prefixDecodedChars: number;
    totalDecodedChars: number;
    expectedPrefixChars: number;
    expectedTotalChars: number;
    truncatedBannerVisibleFirst: boolean;
    loadRestEntryVisibleFirst: boolean;
    downloadEntryVisibleFirst: boolean;
    truncatedBannerHiddenAfterContinue: boolean;
    footerDownloadEntryVisibleAfterContinue: boolean;
}

export interface EvidencePayload {
    plan: string;
    task: string;
    runId: string | null;
    startedAt: string;
    finishedAt: string | null;
    caliber: { commit: string | null; dirty: boolean | null };
    pg: { container: string; database: string; user: string } | null;
    uiUrl: string;
    viewport: { width: number; height: number } | null;
    fixture: FixtureState | null;
    e6: E6Record | null;
    e5: E5Record | null;
    bl443: string;
    notes: string[];
}

export const evidence: EvidencePayload = {
    plan: "PLAN-0683 (BL-381)",
    task: "T3.1 E5/E6 真栈证据（A 路线）",
    runId: process.env.XIHE_E2E_RUN_ID ?? null,
    startedAt: new Date().toISOString(),
    finishedAt: null,
    caliber: { commit: null, dirty: null },
    pg: null,
    uiUrl: UI_URL,
    viewport: null,
    fixture: null,
    e6: null,
    e5: null,
    bl443: BL443_NOTE,
    notes: [
        "fixture-only: 先真 UI 上传 ~10 KiB 文本附件，再用一条 psql 事务把字节换成 12 MiB 并同步 " +
            "files.size_bytes / messages.attachments.size；产品实现与阈值未改。",
        "E6 方向：会话默认锚定底部（last-anchor），故「首屏之外」= 初始视口上方；判据为垂直距离 " +
            "≥ 2 × message-scroller-viewport 高度。方向是实现事实，非判据放宽。",
        "填充消息只把被侧消息 created_at 前移 120 分钟并插入更晚 10 分钟的文本行，不触碰 " +
            "chat_runs / session_participants 语义。",
    ],
};

let fixture: FixtureState | null = null;
let journeyCtx: JourneyContext | null = null;

/**
 * 跨模块写入夹具状态。
 *
 * <p>准备步骤在 UI 模块里执行，读取仍走 `requireFixture` / `requireJourney`，避免 ESM 导入绑定不可赋值。
 */
export function setFixtureState(value: FixtureState | null): void {
    fixture = value;
}

/** 跨模块写入身份状态（同 {@link setFixtureState} 的写入面）。 */
export function setJourneyCtxState(value: JourneyContext | null): void {
    journeyCtx = value;
}

// ---------------------------------------------------------------------------
// 小工具：证据落点 / caliber / psql
// ---------------------------------------------------------------------------

/** 工作区根标记（与 xhkit perf 同口径）。 */
export function resolveOneRoot(): string {
    const hostRoot = process.env.XIHE_WORKSPACE_HOST_ROOT;
    const start = hostRoot ? path.resolve(hostRoot, "../../..") : process.cwd();
    let dir = path.resolve(start);
    for (;;) {
        if (existsSync(path.join(dir, "A03-xihe", "packages", "xhkit", "package.json"))) {
            return dir;
        }
        const parent = path.dirname(dir);
        if (parent === dir) break;
        dir = parent;
    }
    throw new Error(
        `[PLAN-0683] cannot find the one workspace from ${start}; expected ` +
            "A03-xihe/packages/xhkit/package.json (one root marker)",
    );
}

// 归档位优先，其次未归档路径；仓库根旧路径不再存在。
export const PLAN_EVIDENCE_SUFFIXES = [
    path.join("plans", "archive", "PLAN-0683-XH-bl381-attachment-preview-budget", "evidence"),
    path.join("plans", "PLAN-0683-XH-bl381-attachment-preview-budget", "evidence"),
];

export function resolveEvidenceDir(): string {
    const oneRoot = resolveOneRoot();
    for (const suffix of PLAN_EVIDENCE_SUFFIXES) {
        const directory = path.join(oneRoot, suffix);
        if (existsSync(directory)) return directory;
    }
    throw new Error(
        `[PLAN-0683] one workspace at ${oneRoot} has no ${PLAN_EVIDENCE_SUFFIXES.join(" or ")}/; ` +
            "raw evidence must land in the PLAN",
    );
}

export function runIdSlug(): string {
    return (process.env.XIHE_E2E_RUN_ID ?? "no-run-id").replace(/[^A-Za-z0-9._-]+/g, "_");
}

export function repoCaliber(): { commit: string | null; dirty: boolean | null } {
    try {
        const root = path.resolve(process.cwd(), "../..");
        const commit = String(
            execFileSync("git", ["-C", root, "rev-parse", "HEAD"], { encoding: "utf8" }),
        ).trim();
        const status = String(
            execFileSync("git", ["-C", root, "status", "--porcelain"], { encoding: "utf8" }),
        );
        return { commit, dirty: status.trim().length > 0 };
    } catch (error) {
        console.warn(
            `[PLAN-0683] git caliber unavailable: ${error instanceof Error ? error.message : error}`,
        );
        return { commit: null, dirty: null };
    }
}

export function sqlLiteral(value: string): string {
    return `'${value.replace(/'/g, "''")}'`;
}

/** `docker exec psql`：容器/库/用户全部来自 runner 注入的 env，禁止硬编码。 */
export function psql(sql: string): string {
    if (!HAS_STACK) throw new Error("[PLAN-0683] psql(): isolated host stack env is missing");
    const output = execFileSync(
        "docker",
        [
            "exec",
            PG.container,
            "psql",
            "-X",
            "-A",
            "-t",
            "-U",
            PG.user,
            "-d",
            PG.database,
            "-c",
            sql,
        ],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    );
    return String(output).trim();
}

export function psqlScalar(sql: string): string {
    const raw = psql(sql);
    if (raw === "") return "";
    return (raw.split("\n")[0] ?? "").trim();
}

export function psqlNumber(sql: string): number {
    const raw = psqlScalar(sql);
    const parsed = Number(raw);
    if (!Number.isFinite(parsed)) {
        throw new Error(`[PLAN-0683] psql 数值解析失败: ${JSON.stringify(raw)} (${sql})`);
    }
    return parsed;
}

// ---------------------------------------------------------------------------
// 小工具：夹具构造
// ---------------------------------------------------------------------------

/** 真上传用的小样本（~10 KiB ASCII 文本），保证预算远大于它。 */
export function buildOriginalCsv(): Buffer {
    const lines = ["id,fixture,note"];
    while (Buffer.byteLength(`${lines.join("\n")}\n`, "utf8") < ORIGINAL_UPLOAD_TARGET_BYTES) {
        lines.push(`${lines.length},plan-0683-fixture-only,original-upload`);
    }
    return Buffer.from(`${lines.join("\n")}\n`, "utf8");
}

/**
 * 12 MiB 换字节样本：fixture 头 + 512 字符短行。
 * 用短行而不是一整行超长 token，是为了避免极端换行测量把浏览器渲染拖成病理复杂度；
 * 头之后的字节全部是 ASCII，因此解码字符数可以精确验算。
 */
export function buildFixtureBytes(): Buffer {
    const line = `${"0123456789abcdef".repeat(32)}\n`;
    const header = Buffer.from(FIXTURE_HEADER_TEXT, "utf8");
    const bodyBytes = FIXTURE_BYTES - header.byteLength;
    const repeated = Buffer.from(
        line.repeat(Math.ceil(bodyBytes / Buffer.byteLength(line))),
        "utf8",
    );
    const body = repeated.subarray(0, bodyBytes);
    const merged = Buffer.concat([header, body]);
    if (merged.byteLength !== FIXTURE_BYTES) {
        throw new Error(`[PLAN-0683] 夹具字节构造失败: ${merged.byteLength} != ${FIXTURE_BYTES}`);
    }
    return merged;
}

export function buildFillerContent(index: number): string {
    const rows: string[] = [];
    for (let line = 0; line < 40; line++) {
        rows.push(`filler ${index + 1}.${line + 1} PLAN-0683 首屏外高度占位文本行`);
    }
    return rows.join("\n");
}

export function buildFillerValues(sessionId: string, branchId: string): string {
    const rows: string[] = [];
    for (let index = 0; index < FILLER_MESSAGE_COUNT; index++) {
        rows.push(
            `(${sqlLiteral(randomUUID())}, ${sqlLiteral(sessionId)}, ${sqlLiteral(branchId)}, ` +
                `'USER', ${sqlLiteral(buildFillerContent(index))}, ` +
                `now() - interval '${FILLER_AGE_MINUTES} minutes' + interval '${index} seconds')`,
        );
    }
    return rows.join(",\n");
}

/**
 * CP 在 Windows 上把 `/data/xihe/attachments` 落在「当前盘符根」，DB 里存 `\data\...`（无盘符）。
 * Node 的 `path.resolve` 用本进程当前盘符补全；不一致时下一步 `statSync` 立刻失败（夹具失败退出）。
 */
export function resolveStoragePath(storagePath: string): string {
    if (storagePath.length === 0) throw new Error("[PLAN-0683] files.storage_path 为空");
    if (path.isAbsolute(storagePath)) return path.resolve(storagePath);
    return path.resolve(process.cwd(), "../..", storagePath);
}

// ---------------------------------------------------------------------------
// 小工具：网络观测 / 几何 / 等待
// ---------------------------------------------------------------------------

export function isAttachmentFileUrl(url: string): boolean {
    try {
        return new URL(url).pathname.startsWith("/api/v1/files/");
    } catch {
        return false;
    }
}

/** 只记录附件内容端点（`/api/v1/files/*`）的请求与响应，别的流量不参与判据。 */
export function watchFileRequests(page: Page): FileWireRecord[] {
    const records: FileWireRecord[] = [];
    page.on("request", (request: Request) => {
        if (!isAttachmentFileUrl(request.url())) return;
        records.push({
            url: request.url(),
            method: request.method(),
            headers: request.headers(),
            status: null,
            responseHeaders: null,
        });
    });
    page.on("response", (response: Response) => {
        if (!isAttachmentFileUrl(response.url())) return;
        const url = response.url();
        const record = records.findLast((item) => item.url === url && item.status === null);
        if (!record) return;
        record.status = response.status();
        record.responseHeaders = response.headers();
    });
    return records;
}

export function headerOf(record: FileWireRecord, name: string): string | null {
    const value = record.responseHeaders?.[name];
    return value ?? null;
}

/**
 * 负向观测窗口：E6 判据是「不交互就没有附件内容请求」。用显式窗口轮询而不是固定睡眠——
 * 命中请求立即判红，窗口长度写进证据。
 */
export async function expectNoFileRequests(
    records: FileWireRecord[],
    matches: (record: FileWireRecord) => boolean,
    windowMs: number,
    label: string,
): Promise<void> {
    const deadline = Date.now() + windowMs;
    for (;;) {
        const hits = records.filter(matches);
        expect(hits, `${label}（观测窗口 ${windowMs}ms，命中 ${hits.length} 次）`).toHaveLength(0);
        if (Date.now() >= deadline) return;
        await new Promise((resolve) => setTimeout(resolve, 150));
    }
}

export function requireFixture(): FixtureState {
    if (!fixture) throw new Error("[PLAN-0683] beforeAll 未完成夹具准备（缺少隔离栈环境）");
    return fixture;
}

export function requireJourney(): JourneyContext {
    if (!journeyCtx) throw new Error("[PLAN-0683] beforeAll 未完成身份准备");
    return journeyCtx;
}

/** 消息条数稳定（readiness-by-polling，禁固定 sleep）。 */
