/**
 * fake LLM 服务器的端口/链脚本、provider 表与请求基础工具。
 *
 * <p>由 `fake-llm-server.mjs` 拆分而来。
 */
import { CHAIN_SCRIPTS } from "../chain-scripts.mjs";

export const port = Number(process.env.XIHE_FAKE_LLM_PORT ?? "13642"),
    mode = process.env.XIHE_FAKE_LLM_MODE ?? "success";
export const pendingSpawnResponses = new Set();

// mode=chain: run a scripted sequence of existing modes for one conversation.
// The script name comes from XIHE_FAKE_LLM_MODE ("chain:<name>");
// each step is just an existing mode name — per-step parameters stay with each
// mode's marker convention (the spec embeds the marker in the matching turn's
// user message). The cursor is keyed by the conversation fingerprint (first
// system + first user message — both fixed in the session's first round, so
// later assistant/tool turns cannot drift it); separate sessions never share
// a cursor. An exact retry of the served turn (same full-messages
// fingerprint) replays the same step instead of advancing, so agent-side LLM
// retries cannot desync the chain. Exhaustion serves "text" (plain success).
export const chainName = mode.startsWith("chain:") ? mode.slice("chain:".length) : "";
export const chainScript = chainName ? (CHAIN_SCRIPTS[chainName] ?? null) : null;
export const chainSessions = new Map();
if (chainName && !chainScript) {
    console.error(
        `[fake-llm] unknown chain script "${chainName}"; every request falls back to success`,
    );
}
export function resolveChainMode(requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    // 会话指纹取「首条 system + 首条 user」——两条都在会话第一轮就固定，
    // 不随后续 assistant/tool 轮次漂移（messages[0..2] 在首轮无 system 时会漂）。
    const systemMsg = messages.find((m) => m.role === "system");
    const firstUser = messages.find((m) => m.role === "user");
    const sessionFp = JSON.stringify([
        systemMsg ? String(systemMsg.content ?? "").slice(0, 400) : null,
        firstUser ? String(firstUser.content ?? "").slice(0, 400) : null,
    ]);
    // 两条激活通道：① 启动期 env `XIHE_FAKE_LLM_MODE=chain:<name>`（整机一条链）；
    // ② spec 在首条 user 消息里写 `XIHE-E2E-CHAIN <name>`（按会话激活，无需改 runner
    //    的 --llm-mode，多个 spec 可在一个栈上共存）。env 优先。
    let script = chainScript;
    if (!script && firstUser) {
        const marker = String(firstUser.content ?? "").match(/XIHE-E2E-CHAIN\s+([A-Za-z0-9_-]+)/);
        if (marker) script = CHAIN_SCRIPTS[marker[1]] ?? null;
        if (marker && !script) {
            console.error(
                `[fake-llm] unknown chain script "${marker[1]}" from XIHE-E2E-CHAIN marker`,
            );
        }
    }
    if (!script) return null;
    const activeChainName = script === chainScript && chainName ? chainName : "marker";
    const turnFp = JSON.stringify(
        messages.map((m) => [m.role, String(m.content ?? "").slice(0, 200)]),
    );
    let state = chainSessions.get(sessionFp);
    if (!state) {
        state = { served: 0, lastTurnFp: "" };
        chainSessions.set(sessionFp, state);
    }
    const lastMessage = messages[messages.length - 1];
    // 一轮用户消息可能触发多个 LLM 请求（请求1 → 工具调用 → 工具结果 → 请求2…）。
    // 只有「最后一条是新的 user 消息」才推进游标；轮内续请求（tool/assistant 结尾）
    // 与完全相同的重试都**重放当前步**，让 builder 自己的 followUp 分支收尾——
    // 否则一轮会吃掉两步，链从第 2 轮起整体错位（实测推理）。
    const freshTurn = lastMessage?.role === "user";
    let index;
    if (turnFp === state.lastTurnFp) {
        index = state.served - 1; // exact retry of the served request: replay its step
    } else if (freshTurn) {
        index = state.served; // a new user turn advances the chain
        state.served += 1;
        state.lastTurnFp = turnFp;
    } else {
        index = Math.max(state.served - 1, 0); // mid-turn continuation: replay this turn's step
    }
    if (index < 0) index = 0;
    if (index >= script.length) {
        console.log(
            `[fake-llm] chain "${activeChainName}" exhausted after ${script.length} steps → success fallback`,
        );
        return "text";
    }
    return script[index];
}

export const providers = {
    openai: {
        key: "sk-fake-openai-key",
        models: ["fake-openai", "fake-openai-asr"],
    },
    deepseek: {
        key: "fake-deepseek-key",
        models: ["fake-deepseek"],
    },
};

export function providerFor(pathname) {
    if (pathname.startsWith("/openai/")) return "openai";
    if (pathname.startsWith("/deepseek/")) return "deepseek";
    return null;
}

export function json(response, status, body) {
    response.writeHead(status, { "Content-Type": "application/json" });
    response.end(JSON.stringify(body));
}

export function authorized(request, provider) {
    if (mode === "invalid") return false;
    return request.headers.authorization === `Bearer ${providers[provider].key}`;
}

export async function readBody(request) {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    return Buffer.concat(chunks).toString("utf8");
}

// ── chat-completions SSE 信封（唯一实现）─────────────────────────────────────
// 事件族只挑选语义（文本 / 工具调用 / 收尾），分片形状与字段顺序冻结在这里：
// 线协议字节序列（`data: ` 前缀、JSON 字段顺序、`\n\n` 帧尾、`[DONE]`）只此一处，
// 任何协议改动都不需要再同步 4 个文件。
// 依赖方向：completions-*.mjs → core.mjs，core.mjs 不反向 import 任何 completion
// 模块，否则 `completions-core ⇄ completions-tools/jobs` 会成 ESM 环。

/** 写出一个 SSE 事件帧：`data: <JSON>\n\n`。帧内字段顺序即线协议，勿随意重排。 */
export function writeEvent(response, payload) {
    response.write(`data: ${JSON.stringify(payload)}\n\n`);
}

/** 文本增量分片（`delta.content`）。 */
export function writeText(response, content) {
    writeEvent(response, { choices: [{ delta: { content } }] });
}

/**
 * 单个 tool-call 增量分片（`index` 缺省 0）+ `finish_reason: "tool_calls"` 终止帧。
 *
 * @param {import("node:http").ServerResponse} response
 * @param {string} id 工具调用 id（对应 ToolMessage 的 `tool_call_id`）
 * @param {string} name 工具名
 * @param {unknown} args 工具参数，由本函数序列化为 JSON 字符串增量
 * @param {number} [index] 同一响应内多个调用时的序号
 */
export function writeToolCall(response, id, name, args, index = 0) {
    writeToolCalls(response, [{ index, id, name, arguments: args }]);
}

/**
 * 一次响应里多个 tool-call：所有调用放在**同一** delta 帧里（各自带 `index`），
 * 再补一个 `finish_reason: "tool_calls"` 终止帧——与单调用路径的帧序列一致。
 *
 * @param {import("node:http").ServerResponse} response
 * @param {ReadonlyArray<{ id: string, name: string, arguments: unknown, index?: number }>} calls
 */
export function writeToolCalls(response, calls) {
    writeEvent(response, {
        choices: [
            {
                delta: {
                    tool_calls: calls.map((call) => ({
                        index: call.index ?? 0,
                        id: call.id,
                        type: "function",
                        function: { name: call.name, arguments: JSON.stringify(call.arguments) },
                    })),
                },
                finish_reason: null,
            },
        ],
    });
    writeEvent(response, { choices: [{ delta: {}, finish_reason: "tool_calls" }] });
}

/** 流收尾帧：`data: [DONE]\n\n`（非 JSON，SSE 客户端按字面量识别）。 */
export function writeDone(response) {
    response.end("data: [DONE]\n\n");
}
