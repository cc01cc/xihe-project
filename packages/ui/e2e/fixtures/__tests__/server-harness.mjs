// fixture 自测共享样板：起 fixture 子进程 → 从 stdout 的 ready 行回填端口 → 幂等关闭。
// 只抽「进程启停」本身：各 fixture 的就绪行格式、env 与 HTTP base 路径仍由调用方给出。
// 关闭语义与原先 4 份手写实现逐字保持：SIGTERM → 2s 等待 → SIGKILL 兜底 → 断言真退出。
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";

export const READY_TIMEOUT_MS = 5_000;
const STOP_WAIT_MS = 2_000;

/**
 * 起 fixture 子进程，并用 stdout 中首个 `readyPattern` 匹配回填真实端口。
 * @param {object} options
 * @param {string} options.script fixture 入口的绝对路径
 * @param {Record<string, string>} [options.env] 追加/覆盖的 env（默认继承 process.env）
 * @param {RegExp} options.readyPattern 需含一个端口捕获组
 * @param {string} options.label 错误信息里的 fixture 名（如 "fake-mcp"）
 * @param {number} [options.timeoutMs]
 * @returns {{ child: import("node:child_process").ChildProcess, ready: Promise<number>, label: string, stderr: () => string }}
 */
export function startServer({
    script,
    env = {},
    readyPattern,
    label,
    timeoutMs = READY_TIMEOUT_MS,
}) {
    const child = spawn(process.execPath, [script], {
        env: { ...process.env, ...env },
        stdio: ["ignore", "pipe", "pipe"],
    });
    let stderr = "";
    child.stderr.on("data", (chunk) => {
        stderr += chunk;
    });
    const ready = new Promise((resolve, reject) => {
        let stdout = "";
        const timer = setTimeout(
            () => reject(new Error(`${label} 未在 ${timeoutMs}ms 内就绪: ${stdout}${stderr}`)),
            timeoutMs,
        );
        child.stdout.on("data", (chunk) => {
            stdout += chunk;
            const match = stdout.match(readyPattern);
            if (match) {
                clearTimeout(timer);
                resolve(Number(match[1]));
            }
        });
        child.once("error", reject);
        child.once("exit", (code, signal) => {
            clearTimeout(timer);
            reject(new Error(`${label} 提前退出 code=${code} signal=${signal}: ${stderr}`));
        });
    });
    return { child, ready, label, stderr: () => stderr };
}

/**
 * 停服并证明进程真的走了：SIGTERM → `STOP_WAIT_MS` 内退出，否则 SIGKILL 兜底再断言。
 * 幂等：进程已退出时跳过 kill，直接走退出断言，重复调用不会重复发信号。
 * @param {{ child: import("node:child_process").ChildProcess, label?: string }} server
 */
export async function stopServer(server) {
    const { child, label = "fixture" } = server;
    if (child.exitCode === null && child.signalCode === null) {
        child.kill("SIGTERM");
        await Promise.race([
            once(child, "exit"),
            new Promise((resolve) => setTimeout(resolve, STOP_WAIT_MS)),
        ]);
    }
    if (child.exitCode === null && child.signalCode === null) {
        child.kill("SIGKILL");
        await once(child, "exit");
    }
    assert.ok(
        child.exitCode !== null || child.signalCode !== null,
        `${label} 进程未退出（exitCode=${child.exitCode} signal=${child.signalCode}）`,
    );
}

/**
 * port 0 自测的核心断言：关掉后该端口不得再有人监听。
 * @param {number} port
 * @param {string} label fixture 名（如 "fake-llm"）
 */
export async function assertPortClosed(port, label) {
    await assert.rejects(
        fetch(`http://127.0.0.1:${port}/health`, { signal: AbortSignal.timeout(2_000) }),
        /fetch failed|ECONNREFUSED/,
        `${label} 关闭后端口 ${port} 仍在监听`,
    );
}
