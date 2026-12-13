/**
 * ui-mock-shot 的 dev server 起停、端口探测与 env 快照。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import process from "node:process";
import { uiRoot } from "./base.mjs";

export function freePort() {
    return new Promise((resolve, reject) => {
        const server = net.createServer();
        server.once("error", reject);
        server.listen(0, "127.0.0.1", () => {
            const { port } = server.address();
            server.close(() => resolve(port));
        });
    });
}

export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * 单次探活的上限。**没有它就是一个真 bug**：`fetch` 默认没有超时，只要有一次请求挂住，
 * `while` 循环就再也检查不到 deadline，于是"探活失败"被报成"120 s 没就绪"——现象与根因脱钩。
 */
export const PROBE_ATTEMPT_TIMEOUT_MS = 2000;
/** 自起 dev server 的启动预算：vite 冷启动 + 首次优化依赖，实测 1~5 s，留足余量。 */
export const BOOT_TIMEOUT_MS = 120000;
/**
 * `--url` 复用已有 server 的探活预算：它**必须快速失败** ——
 * 用户语义是"复用已经起好的 server"，探不到就该立刻说，而不是等两分钟。
 */
export const REUSE_PROBE_TIMEOUT_MS = 5000;

/** 把 fetch 的各种失败压成一行人话（ECONNREFUSED / 超时 / 代理 / DNS 要能分辨）。 */
export function describeFetchError(error) {
    if (error?.name === "TimeoutError" || error?.name === "AbortError") {
        return "超时 " + PROBE_ATTEMPT_TIMEOUT_MS + " ms";
    }
    const cause = error?.cause;
    if (cause?.code) return String(cause.code);
    if (cause?.message) return String(cause.message).slice(0, 120);
    return String(error?.message ?? error).slice(0, 120);
}

/** 一次探活 = 一个 URL + 独立超时 + 耗时/错误码（失败也要有信息量，不能只抛一句）。 */
export async function probeOnce(url) {
    const startedAt = Date.now();
    try {
        const res = await fetch(url, {
            method: "GET",
            signal: AbortSignal.timeout(PROBE_ATTEMPT_TIMEOUT_MS),
        });
        return {
            url,
            ok: res.ok,
            status: res.status,
            ms: Date.now() - startedAt,
            error: res.ok ? null : "HTTP " + res.status,
        };
    } catch (error) {
        return {
            url,
            ok: false,
            status: null,
            ms: Date.now() - startedAt,
            error: describeFetchError(error),
        };
    }
}

/**
 * 候选探活地址。为什么要四个：本机 `localhost` 可能先落 `::1` 也可能先落 `127.0.0.1`，
 * 而 vite 的 `--host` 决定它到底听哪一族；**探活目标与真实监听地址不一致时，现象只是超时**，
 * 从报错里看不出是"没起"还是"起在另一族"。所以四个都试，并在失败时全部打印出来。
 *
 * 顺序：实际 base（vite 打印的 host）→ 127.0.0.1 → localhost → [::1]。
 */
export function candidateBases(base) {
    const urls = [];
    const add = (url) => {
        if (url && !urls.includes(url)) urls.push(url);
    };
    add(base);
    let port = "";
    try {
        port = new URL(base).port;
    } catch {
        return urls;
    }
    if (port) {
        add("http://127.0.0.1:" + port);
        add("http://localhost:" + port);
        add("http://[::1]:" + port);
    }
    return urls;
}

/** TCP 层诊断：区分"没人监听"（连接被拒）与"监听了但 HTTP 不应答"（连上却超时）。 */
export function probeTcp(host, port, timeoutMs = 1500) {
    return new Promise((resolve) => {
        const startedAt = Date.now();
        const socket = net.connect({ host, port });
        const done = (result) => {
            try {
                socket.destroy();
            } catch {
                // 销毁失败不影响结论
            }
            resolve({ host, port, ms: Date.now() - startedAt, ...result });
        };
        socket.setTimeout(timeoutMs, () => done({ ok: false, error: "超时 " + timeoutMs + " ms" }));
        socket.once("connect", () => done({ ok: true, remote: socket.remoteAddress }));
        socket.once("error", (error) => done({ ok: false, error: error.code || error.message }));
    });
}

/** 把"试过哪些 URL、各自试了几次、最后一次错在哪"拼成可读报告（探活失败时唯一的现场）。 */
export function formatProbeReport(rows, tcpRows, note) {
    const lines = [note];
    for (const row of rows) {
        lines.push(
            "  " +
                (row.url ?? row.base) +
                "   尝试 " +
                row.attempts +
                " 次  最后一次 " +
                (row.lastMs ?? "-") +
                " ms  " +
                (row.lastError ?? "ok"),
        );
    }
    if (tcpRows.length > 0) {
        lines.push("TCP 直连诊断：");
        for (const row of tcpRows) {
            lines.push(
                "  " +
                    row.host +
                    ":" +
                    row.port +
                    "  " +
                    (row.ok
                        ? "端口在听（" + row.ms + " ms, remote " + row.remote + "）"
                        : row.error + "（" + row.ms + " ms）"),
            );
        }
    }
    return lines.join("\n");
}

/**
 * 等待 dev server 就绪：**每一轮并行探全部候选**，每个请求各自带超时。
 * 成功返回实际探通的那个 base（可能不是脚本猜的那一个 —— 这正是本函数存在的意义）。
 */
/** 从候选 URL 里取出要直连诊断的 (host, port) 对（去重）。 */
export function tcpTargets(bases) {
    const seen = new Set();
    const targets = [];
    for (const base of bases) {
        let parsed;
        try {
            parsed = new URL(base);
        } catch {
            continue;
        }
        const host = parsed.hostname.replace(/^\[|\]$/g, "");
        const port = parsed.port;
        if (!host || !port) continue;
        const key = host + ":" + port;
        if (seen.has(key)) continue;
        seen.add(key);
        targets.push({ host, port: Number(port) });
    }
    return targets;
}

/**
 * @param bases 候选 base URL（顺序即优先级）
 * @param child 自起的 dev server 进程；null = 复用外部 server
 * @param timeoutMs 总预算
 * @param options.failFastWhenNoListener 复用模式下为 true：连 TCP 都没人听时立刻失败（不等满预算）
 *        —— "指向空端口必须快速失败"这条判据就落在这里；自起模式不能这么做，vite 还没绑呢。
 */
export async function waitForServer({ bases, child, timeoutMs, options = {} }) {
    const failFastWhenNoListener = options.failFastWhenNoListener === true;
    const deadline = Date.now() + timeoutMs;
    const stats = bases.map((base) => ({ base, attempts: 0, lastError: null, lastMs: null }));
    let round = 0;
    /** 一旦 TCP 确认"有端口在听"，失败报告就带上它 —— 这是"听了但 HTTP 不应答"的唯一证据。 */
    let lastTcpRows = [];
    while (Date.now() < deadline) {
        round += 1;
        if (child?.spawnError) {
            throw new Error("dev server 启动失败: " + child.spawnError);
        }
        if (child && child.exitCode !== null) {
            throw new Error("dev server 提前退出，exitCode=" + child.exitCode);
        }
        const results = await Promise.all(bases.map((base) => probeOnce(base + "/settings")));
        results.forEach((result, index) => {
            const stat = stats[index];
            stat.attempts += 1;
            stat.lastError = result.error;
            stat.lastMs = result.ms;
            if (result.ok) stat.ready = true;
        });
        const hit = stats.find((stat) => stat.ready);
        if (hit) {
            return {
                base: hit.base,
                readyVia: hit.base + "/settings",
                attempts: hit.attempts,
            };
        }
        // 试过 3 轮仍全失败 ⇒ 用 TCP 直连判断"到底有没有人在听"，别把"没起"和"起在别处"混成一句超时。
        if (round >= 3) {
            const tcpRows = await Promise.all(
                tcpTargets(bases).map((item) => probeTcp(item.host, item.port)),
            );
            const anyListening = tcpRows.some((row) => row.ok);
            if (anyListening) {
                lastTcpRows = tcpRows;
            } else if (failFastWhenNoListener) {
                throw new Error(
                    formatProbeReport(
                        stats,
                        tcpRows,
                        "端口没有监听（TCP 也连不上）—— 快速失败，不占满预算：",
                    ),
                );
            }
        }
        await sleep(300);
    }
    // 预算用完：优先用过程中已经拿到的 TCP 证据，没有就现探一次（失败报告必须带这一层）。
    const tcpRows =
        lastTcpRows.length > 0
            ? lastTcpRows
            : await Promise.all(tcpTargets(bases).map((item) => probeTcp(item.host, item.port)));
    throw new Error(
        formatProbeReport(
            stats,
            tcpRows,
            "dev server 在 " +
                timeoutMs +
                " ms 内没有就绪。探测记录（每次探活上限 " +
                PROBE_ATTEMPT_TIMEOUT_MS +
                " ms）：",
        ),
    );
}

export function killTree(child) {
    if (!child || child.exitCode !== null) return;
    if (process.platform === "win32") {
        spawnSync("taskkill", ["/pid", String(child.pid), "/T", "/F"], { stdio: "ignore" });
    } else {
        child.kill("SIGTERM");
    }
}

/**
 * vite 自己打印的地址（`Local: http://<host>:<port>/`）—— 这是"脚本实际绑定的 host"的唯一可信来源：
 * 我们在命令行上写 `--host 127.0.0.1`，但真正监听哪一族由 vite 决定，探活必须以它为准（其次才兜候选）。
 */
export function boundBaseFromLog(log, fallbackBase) {
    const matches = [...log.matchAll(/Local:\s+(https?:\/\/[^\s]+)/g)];
    if (matches.length === 0) return fallbackBase;
    const raw = matches[matches.length - 1][1].replace(/\/$/, "");
    return URL.canParse(raw) ? raw : fallbackBase;
}

/**
 * 临时 dev server 的 mock 开关：**显式注入，不靠父进程继承**。
 * 未设 ⇒ 补 `1` 并打一行说明（暗改不算修 —— 不打印就等于没人知道这批图是 mock 态拍的）；
 * 显式设成非 `1` ⇒ WARN（那是排障用法，必须留痕，免得有人拿它当交付图）。
 * `--url` 复用分支不在此列：外接真栈时 mock 态由调用方负责。
 */
export function mockApiEnvPatch() {
    const raw = process.env.XIHE_UI_MOCK_API;
    if (raw === undefined || raw === "") {
        console.log("[ui-mock-shot] XIHE_UI_MOCK_API 未设置 ⇒ 临时 dev server 默认补 1（mock 态）");
        return { XIHE_UI_MOCK_API: "1" };
    }
    if (raw !== "1") {
        console.warn(
            "[ui-mock-shot] WARN XIHE_UI_MOCK_API=" +
                raw +
                " ⇒ 临时 dev server 不是 mock 态，这样拍的图不能当 mock 交付图",
        );
    }
    return { XIHE_UI_MOCK_API: raw };
}

/**
 * mock 侧**会影响渲染**的开关清单。
 *
 * <p>为什么 manifest 必须记它们：这些开关切换的是同一份夹具的**不同状态**（例如
 * `XIHE_UI_MOCK_ENV_STORAGE_MODE=managed_import` 让环境页显示「托管副本 + 冻结提示」），
 * 而 env 是**进程级** ⇒ 同一个 commit 能拍出两组外观完全不同、却都「sha 稳定、exit 0」的图。
 * 在此之前 manifest 只有 `server` 与 `browser` 两个变量维度，**没有任何字段能区分这两组图** ——
 * 那不是文档没写，是证据缺口：事后无法证明某张图对应哪个状态。</p>
 *
 * <p>只记**被设置过**的键（未设置的键不出现在 `env` 里，避免让人误以为脚本改写了它们）；
 * 加新开关时**必须**同时加进本清单，否则又回到「靠反推才知道」的老路。</p>
 */
export const MOCK_ENV_KEYS = [
    "XIHE_UI_MOCK_API",
    "XIHE_UI_MOCK_DENIED",
    "XIHE_UI_MOCK_NONADMIN",
    "XIHE_UI_MOCK_MEMBER_VIEWER",
    "XIHE_UI_MOCK_ENV_STORAGE_MODE",
];

export function mockEnvSnapshot(env = process.env) {
    const snapshot = {};
    for (const key of MOCK_ENV_KEYS) {
        const value = env[key];
        if (value !== undefined && value !== "") snapshot[key] = value;
    }
    return snapshot;
}

/** 起一个临时 vite dev server（只在没给 --url 时用）。 */
export async function startServer() {
    const port = await freePort();
    const base = "http://127.0.0.1:" + port;
    // 直接跑 vite 的入口：经 pnpm 转一层在 Windows 上会 spawn EINVAL（.cmd 不能无 shell 直跑），
    // 而且多一层进程会让 taskkill 的树杀更容易漏。vite 的 package.json 不在 exports 里，
    // 所以只能按文件路径读 bin 字段（不 require，绕开 exports 限制）。
    const viteDir = path.join(uiRoot, "node_modules", "vite");
    const vitePkg = JSON.parse(fs.readFileSync(path.join(viteDir, "package.json"), "utf8"));
    const viteBin = path.join(viteDir, String(vitePkg.bin.vite));
    // 显式绑 127.0.0.1：vite 默认只听 localhost，在 Windows 上可能只落 ::1。
    // 但**不假设**它一定按我们说的绑 —— 探活失败时会连同 vite 打印的 Local: 一起报出来。
    const childEnv = { ...process.env, ...mockApiEnvPatch() };
    const child = spawn(
        process.execPath,
        [viteBin, "--host", "127.0.0.1", "--port", String(port), "--strictPort"],
        {
            cwd: uiRoot,
            // **必须显式给 env**：不给就继承父进程 ⇒ 父 shell 没设 mock 开关时，这里跑的是
            // 「真应用 + 无后端」，而 app 镜头照样能 goto、#app 照常挂载、不触发 /login 守卫
            // ⇒ 截出一张「看着像正常产品页」的空壳图，且 exit 0 / sha 稳定 / 无任何 WARN
            // （这是「失败看起来像成功」那一类）。
            env: childEnv,
            stdio: ["ignore", "pipe", "pipe"],
            shell: false,
        },
    );
    let log = "";
    child.stdout.on("data", (chunk) => {
        log += chunk.toString();
    });
    child.stderr.on("data", (chunk) => {
        log += chunk.toString();
    });
    // spawn 本身失败（EPERM/EINVAL/找不到 bin）时 exitCode 可能永远为 null，
    // 不接这个事件就会退化成"等 120 s 后说没有就绪"。这类错误必须立刻冒出来。
    child.on("error", (error) => {
        child.spawnError = error.code || error.message;
    });
    let ready = null;
    try {
        await waitForServer({ bases: candidateBases(base), child, timeoutMs: BOOT_TIMEOUT_MS });
        // 等 vite 把 Local: 打出来（已就绪时通常已在日志里），再按实际绑定地址复探一次确认。
        const boundBase = boundBaseFromLog(log, base);
        const candidates = candidateBases(base);
        if (!candidates.includes(boundBase)) candidates.unshift(boundBase);
        ready = await waitForServer({
            bases: candidates,
            child,
            timeoutMs: PROBE_ATTEMPT_TIMEOUT_MS * 2,
        });
    } catch (error) {
        killTree(child);
        throw new Error(
            error.message +
                (log.trim()
                    ? "\n--- vite 输出（末尾 2000 字符）---\n" + log.slice(-2000)
                    : "\n--- vite 无输出 ---"),
            { cause: error },
        );
    }
    return {
        base: ready.base,
        readyVia: ready.readyVia,
        candidates: candidateBases(base).concat(
            [boundBaseFromLog(log, base)].filter((item) => !candidateBases(base).includes(item)),
        ),
        log,
        stop: () => killTree(child),
    };
}

/** 详情态页面可能超一屏：找到“真的被裁掉一段”的容器（>24 px 才算，伪溢出会把整页推 1 px）。 */
