import { createServer } from "node:http";

import { CHAIN_SCRIPTS } from "./chain-scripts.mjs";
import { REASONING_MODE, composeReasoningStream } from "./reasoning-chunks.mjs";

const port = Number(process.env.XIHE_FAKE_LLM_PORT ?? "13642"),
    mode = process.env.XIHE_FAKE_LLM_MODE ?? "success";
const pendingSpawnResponses = new Set();

// PLAN-0648 (mode=chain): run a scripted sequence of existing modes for one
// conversation. The script name comes from XIHE_FAKE_LLM_MODE ("chain:<name>");
// each step is just an existing mode name — per-step parameters stay with each
// mode's marker convention (the spec embeds the marker in the matching turn's
// user message). The cursor is keyed by the conversation fingerprint (first
// system + first user message — both fixed in the session's first round, so
// later assistant/tool turns cannot drift it); separate sessions never share
// a cursor. An exact retry of the served turn (same full-messages
// fingerprint) replays the same step instead of advancing, so agent-side LLM
// retries cannot desync the chain. Exhaustion serves "text" (plain success).
const chainName = mode.startsWith("chain:") ? mode.slice("chain:".length) : "";
const chainScript = chainName ? (CHAIN_SCRIPTS[chainName] ?? null) : null;
const chainSessions = new Map();
if (chainName && !chainScript) {
    console.error(
        `[fake-llm] unknown chain script "${chainName}"; every request falls back to success`,
    );
}
function resolveChainMode(requestBody) {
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
    // 否则一轮会吃掉两步，链从第 2 轮起整体错位（2026-11-04 首跑前实测推理）。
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

const providers = {
    openai: {
        key: "sk-fake-openai-key",
        models: ["fake-openai", "fake-openai-asr"],
    },
    deepseek: {
        key: "fake-deepseek-key",
        models: ["fake-deepseek"],
    },
};

function providerFor(pathname) {
    if (pathname.startsWith("/openai/")) return "openai";
    if (pathname.startsWith("/deepseek/")) return "deepseek";
    return null;
}

function json(response, status, body) {
    response.writeHead(status, { "Content-Type": "application/json" });
    response.end(JSON.stringify(body));
}

function authorized(request, provider) {
    if (mode === "invalid") return false;
    return request.headers.authorization === `Bearer ${providers[provider].key}`;
}

async function readBody(request) {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    return Buffer.concat(chunks).toString("utf8");
}

async function sendCompletion(response, provider, requestBody) {
    // PLAN-0341 T2.2 (mode: overflow): must decide BEFORE the SSE preamble —
    // first attempt returns HTTP 400 context_length_exceeded (maps to Agent
    // CONTEXT_OVERFLOW); the post-compact retry (SUM present) streams success.
    if (mode === "overflow") {
        sendOverflowCompletion(response, requestBody);
        return;
    }

    // PLAN-0648 (mode=chain): the scripted per-conversation mode overrides the
    // startup mode. Exhaustion resolves to "text" here, which falls through the
    // dispatch below into the default success path (plain prose, no tool call).
    const chainResolved = resolveChainMode(requestBody);
    const effectiveMode = chainResolved ?? mode;

    response.writeHead(200, {
        "Content-Type": "text/event-stream",
        "Cache-Control": "no-cache",
        Connection: "close",
    });

    if (
        (effectiveMode === "success" || effectiveMode === "mock") &&
        sendScratchpadPrivacyCompletion(response, requestBody)
    ) {
        return;
    }

    if (effectiveMode === "spawn_agent") {
        sendSpawnAgentCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "approval") {
        sendApprovalCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "credential_acquire") {
        sendCredentialAcquireCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "write_file") {
        sendWriteFileCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "checkpoint_resume") {
        sendCheckpointResumeCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "exec_command") {
        sendExecCommandCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "read_file") {
        sendReadFileCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "repeat") {
        sendRepeatCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "job") {
        sendJobCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "job-cancel") {
        sendJobCancelCompletion(response, requestBody);
        return;
    }

    // PLAN-0660 T5.23: deterministic `ask_user` tool call (chain step `ask_user`).
    if (effectiveMode === "ask_user") {
        sendAskUserCompletion(response, requestBody);
        return;
    }

    // task-724 C1 negative control: a tool call whose name is not in the tool
    // registry. The Agent graph answers it with an error ToolMessage
    // (`<name> is not a valid tool`), and the checkpoint saver must latch
    // instead of persisting the unknown schema. The follow-up turn returns
    // prose so the spec can tell "checkpoint latch" apart from "run crashed".
    if (effectiveMode === "unregistered_schema") {
        sendUnregisteredSchemaCompletion(response, requestBody);
        return;
    }

    if (effectiveMode === "history-marker") {
        sendHistoryMarkerCompletion(response, requestBody);
        return;
    }

    // PLAN-0508 T5.1 transport telemetry categories (default/success mode,
    // marker-gated so one run can cover all three):
    //  - XIHE-E2E-SLOW <ms>: stall before the first chunk (slow first response);
    //  - XIHE-E2E-DROP: tear the SSE stream down right after the preamble
    //    (provider failure with no content, so the attempt ends as an error).
    const lastUser = [...(requestBody.messages ?? [])].reverse().find((m) => m.role === "user");
    const lastUserText = typeof lastUser?.content === "string" ? lastUser.content : "";
    const slowMatch = lastUserText.match(/XIHE-E2E-SLOW\s+(\d+)/);
    if (slowMatch) {
        const delayMs = Math.min(Number(slowMatch[1]), 15000);
        await new Promise((resolve) => setTimeout(resolve, delayMs));
    }
    if (lastUserText.includes("XIHE-E2E-DROP")) {
        await new Promise((resolve) => setTimeout(resolve, 150));
        response.destroy();
        return;
    }

    // PLAN-0658 R9: reasoning 段落（`<think>…</think>` 内联载体，见 reasoning-chunks.mjs）。
    // 两条激活通道：提示词 marker（按消息触发，不改 runner 的 --llm-mode）/ 整机 mode=reasoning。
    // 未命中时返回 null ⇒ 下面的成功路径与既有模式**逐字节不变**。
    const reasoningSegments = composeReasoningStream(lastUserText, {
        force: effectiveMode === REASONING_MODE,
    });
    if (reasoningSegments) {
        await sendReasoningCompletion(response, reasoningSegments);
        return;
    }

    const lastMessage = requestBody.messages?.at(-1)?.content ?? "empty";
    // PLAN-0307 T2.17 (V17): echo the model so a spec can prove that the
    // UI-saved config actually reached the LLM call.
    const modelEcho = requestBody.model ? ` model=${requestBody.model}` : "";
    const chunks = [
        `${provider} fake${modelEcho}`,
        ` response to: ${String(lastMessage).slice(0, 40)}`,
    ];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
        if (mode === "disconnect") {
            response.destroy();
            return;
        }
        await new Promise((resolve) => setTimeout(resolve, 30));
    }
    response.end("data: [DONE]\n\n");
}

function sendScratchpadPrivacyCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    const lastUser = messages.toReversed().find((message) => message.role === "user");
    const text = typeof lastUser?.content === "string" ? lastUser.content : "";
    const lastMessage = messages.at(-1) ?? {};
    const write = text.match(/XIHE-E2E-SCRATCHPAD-WRITE\s+([A-Za-z0-9_-]+)/);
    if (write) {
        const notebookId = scratchpadNotebookIdFrom(messages);
        if (!notebookId) {
            if (scratchpadLastToolWasEmptyOverview(messages)) {
                writeToolCall(response, `call-scratchpad-create-${write[1]}`,
                    "scratchpad_create", {
                        title: `E2E notebook ${write[1]}`,
                        operationKey: `e2e-create-${write[1]}`,
                    });
            } else {
                writeToolCall(response, `call-scratchpad-overview-${write[1]}`,
                    "scratchpad_overview", {});
            }
        } else if (scratchpadLastToolCallName(messages) === "scratchpad_overview"
                || scratchpadLastToolCallName(messages) === "scratchpad_create") {
            const revision = scratchpadRevisionFrom(messages);
            writeToolCall(response, `call-scratchpad-write-${write[1]}`, "scratchpad_append", {
                notebookId,
                revision,
                operationKey: `e2e-append-${write[1]}`,
                body: `E2E_PRIVATE_NOTE_BODY_${write[1]}`,
            });
        } else if (lastMessage.role === "tool") {
            writeText(response, "SCRATCHPAD_WRITE_DONE");
        } else {
            const revision = scratchpadRevisionFrom(messages);
            writeToolCall(response, `call-scratchpad-write-${write[1]}`, "scratchpad_append", {
                notebookId,
                revision,
                operationKey: `e2e-append-${write[1]}`,
                body: `E2E_PRIVATE_NOTE_BODY_${write[1]}`,
            });
        }
        response.end("data: [DONE]\n\n");
        return true;
    }

    const read = text.match(/XIHE-E2E-SCRATCHPAD-READ\s+([A-Za-z0-9_-]+)/);
    if (read) {
        const notebookId = scratchpadNotebookIdFrom(messages);
        if (!notebookId) {
            if (scratchpadLastToolWasEmptyOverview(messages)) {
                writeToolCall(response, `call-scratchpad-create-${read[1]}`,
                    "scratchpad_create", {
                        title: `E2E notebook ${read[1]}`,
                        operationKey: `e2e-create-${read[1]}`,
                    });
            } else {
                writeToolCall(response, `call-scratchpad-read-overview-${read[1]}`,
                    "scratchpad_overview", {});
            }
        } else if (scratchpadLastToolCallName(messages) === "scratchpad_overview"
                || scratchpadLastToolCallName(messages) === "scratchpad_create") {
            writeToolCall(response, `call-scratchpad-read-${read[1]}`, "scratchpad_read", {
                notebookId,
                mode: "lines",
                maxLines: 50,
            });
        } else if (lastMessage.role === "tool") {
            const found = JSON.stringify(messages).includes(`E2E_PRIVATE_NOTE_BODY_${read[1]}`);
            writeText(response, found ? "SCRATCHPAD_READ_CONFIRMED" : "SCRATCHPAD_READ_MISSING");
        } else {
            writeToolCall(response, `call-scratchpad-read-${read[1]}`, "scratchpad_read", {
                notebookId,
                mode: "lines",
                maxLines: 50,
            });
        }
        response.end("data: [DONE]\n\n");
        return true;
    }

    const check = text.match(/XIHE-E2E-SCRATCHPAD-CHECK\s+([A-Za-z0-9_-]+)/);
    if (check) {
        const leaked = JSON.stringify(messages).includes(`E2E_PRIVATE_NOTE_BODY_${check[1]}`);
        writeText(response, leaked ? "SCRATCHPAD_CONTEXT_LEAK" : "SCRATCHPAD_CONTEXT_CLEAR");
        response.end("data: [DONE]\n\n");
        return true;
    }
    return false;
}

/** Recover the latest notebook revision visible in this turn's tool output (0 on a fresh run). */
function scratchpadRevisionFrom(messages) {
    for (const message of messages.toReversed()) {
        if (message.role !== "tool" || typeof message.content !== "string") continue;
        try {
            const parsed = JSON.parse(message.content);
            if (typeof parsed?.revision === "number" && parsed.revision >= 0) {
                return parsed.revision;
            }
        } catch {
            // Non-JSON tool output is not a notebook envelope; keep scanning.
        }
    }
    return 0;
}

function scratchpadNotebookIdFrom(messages) {
    for (const message of messages.toReversed()) {
        if (message.role !== "tool" || typeof message.content !== "string") continue;
        try {
            const parsed = JSON.parse(message.content);
            const notebooks = Array.isArray(parsed?.notebooks) ? parsed.notebooks : [];
            const id = notebooks.find((notebook) => typeof notebook?.id === "string")?.id;
            if (typeof id === "string") return id;
            if (typeof parsed?.id === "string" && typeof parsed?.revision === "number") {
                return parsed.id;
            }
        } catch {
            // Non-JSON tool output is not a scratchpad envelope.
        }
    }
    return "";
}

function scratchpadLastToolWasOverview(messages) {
    const last = messages.at(-1);
    if (last?.role !== "tool" || typeof last.content !== "string") return false;
    try {
        return Array.isArray(JSON.parse(last.content)?.notebooks);
    } catch {
        return false;
    }
}

function scratchpadLastToolCallName(messages) {
    const last = messages.at(-1);
    if (last?.role !== "tool") return "";
    for (const message of messages.slice(0, -1).toReversed()) {
        if (message.role !== "assistant" || !Array.isArray(message.tool_calls)) continue;
        const call = message.tool_calls.find((candidate) => candidate?.id === last.tool_call_id);
        if (call) return call.function?.name ?? "";
    }
    return "";
}

function scratchpadLastToolWasEmptyOverview(messages) {
    const last = messages.at(-1);
    if (last?.role !== "tool" || typeof last.content !== "string") return false;
    try {
        const notebooks = JSON.parse(last.content)?.notebooks;
        return Array.isArray(notebooks) && notebooks.length === 0;
    } catch {
        return false;
    }
}

function writeText(response, content) {
    response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
}

function writeToolCall(response, id, name, args) {
    response.write(
        `data: ${JSON.stringify({
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id,
                                type: "function",
                                function: { name, arguments: JSON.stringify(args) },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        })}\n\n`,
    );
    response.write(
        `data: ${JSON.stringify({ choices: [{ delta: {}, finish_reason: "tool_calls" }] })}\n\n`,
    );
}

/**
 * PLAN-0658 R9: 按 `composeReasoningStream` 的冻结段落表逐段下发（每段一个 delta，
 * 30ms 间隔），因此 reasoning 段落**确实是流式**到达的，而不是一次性整块。
 */
async function sendReasoningCompletion(response, segments) {
    for (const segment of segments) {
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: segment.content } }] })}\n\n`,
        );
        await new Promise((resolve) => setTimeout(resolve, 30));
    }
    response.end("data: [DONE]\n\n");
}

// Deterministic approval flow: each new user turn requests the request_approval
// tool; the corresponding ToolMessage receives a plain answer so the run can
// reach done(success). Earlier tool results in chat history do not suppress a
// fresh approval request on a later user turn.
function sendApprovalCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const followUp = last.role === "tool";

    if (!followUp) {
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-approval-e2e-1",
                                type: "function",
                                function: {
                                    name: "request_approval",
                                    arguments: JSON.stringify({
                                        action: "delete file",
                                        details: "README.md",
                                    }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Approval received. ", "The requested action was approved by the user."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0497 T2.2 (mode: credential_acquire): deterministic acquire_credential
// tool call. The spec embeds the target id in the user message:
// XIHE-E2E-ACQUIRE <credentialId> — the first turn issues the tool call; the
// tool-result follow-up answers with a fixed confirmation that never echoes the
// delivered value, so the spec can prove memory-only delivery (UI, history and
// durable surfaces stay value-free while the run completes successfully).
function sendCredentialAcquireCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const followUp = last.role === "tool";
    if (!followUp) {
        const text = typeof last.content === "string" ? last.content : "",
            marker = text.indexOf("XIHE-E2E-ACQUIRE ");
        if (marker < 0) {
            sendApprovalCompletion(response, requestBody);
            return;
        }
        const credentialId = text
            .slice(marker + "XIHE-E2E-ACQUIRE ".length)
            .trim()
            .split(/\s+/)[0];
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-acquire-credential-e2e-1",
                                type: "function",
                                function: {
                                    name: "acquire_credential",
                                    arguments: JSON.stringify({ credentialId }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }
    const chunks = ["Acquired. ", "OK"];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-292 M1/M3 (mode: write_file): deterministic write_file tool call for
// hermetic grant-hash + recovery specs. The spec embeds a marker in the user
// message: XIHE-E2E-WRITE <path> <content...>. The content is emitted verbatim
// so the approval preview exceeds the 500-char truncation bound and the
// post-approve FS readback can assert the FULL payload survived grant matching.
function sendWriteFileCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    // PLAN-294 M1 made conversation history (including old tool results) part
    // of every request, so "any tool result present" no longer identifies the
    // follow-up phase. The user's marker is the phase signal instead: a fresh
    // write_file request carries a marker in the LAST user message.
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const lastUserHasMarker =
        typeof lastUser?.content === "string" && lastUser.content.includes("XIHE-E2E-WRITE ");
    const followUp = last.role === "tool" || (last.role === "user" && !lastUserHasMarker);

    if (!followUp) {
        const text = typeof last.content === "string" ? last.content : "",
            marker = text.indexOf("XIHE-E2E-WRITE ");
        if (marker < 0) {
            sendApprovalCompletion(response, requestBody);
            return;
        }
        const rest = text.slice(marker + "XIHE-E2E-WRITE ".length),
            sep = rest.indexOf(" ");
        const path = sep > 0 ? rest.slice(0, sep) : rest.trim(),
            content = sep > 0 ? rest.slice(sep + 1) : "";
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-write-file-e2e-1",
                                type: "function",
                                function: {
                                    name: "write_file",
                                    arguments: JSON.stringify({ path, content }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Write completed. ", "The file was written after approval."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0510: exact Host checkpoint-resume lane. The first provider turn emits
// one deterministic pending mutation call; after the matching ToolMessage is
// delivered, the follow-up returns fixed text and never echoes tool arguments.
function sendCheckpointResumeCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {},
        lastUser = [...messages].reverse().find((message) => message.role === "user"),
        text = typeof lastUser?.content === "string" ? lastUser.content : "";
    if (last.role === "tool") {
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: "Continuation completed." } }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    const mutation = text.match(/XIHE-E2E-RESUME-MUTATE\s+([A-Za-z0-9_-]+)/);
    const toolCall = mutation
        ? {
              id: `call-resume-mutate-${mutation[1].slice(0, 48)}`,
              name: "remote_mutate",
              arguments: { operation: "increment" },
          }
        : null;
    if (!toolCall) {
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: "No checkpoint test action." } }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    const toolCallDelta = {
        choices: [
            {
                delta: {
                    tool_calls: [
                        {
                            index: 0,
                            id: toolCall.id,
                            type: "function",
                            function: {
                                name: toolCall.name,
                                arguments: JSON.stringify(toolCall.arguments),
                            },
                        },
                    ],
                },
                finish_reason: null,
            },
        ],
    };
    const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
    response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
    response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
    response.end("data: [DONE]\n\n");
}

// PLAN-0493 T3.2/T4.1 (mode: repeat): emits the SAME glob tool call every turn
// so the observation window deterministically walks both tiers with one
// signature — 2nd identical attempt warns, 3rd/4th are refused without
// execution, 5th escalates to RUN_NO_PROGRESS. The attempt counter derives
// from prior tool messages (executed results and refusals both return as tool
// messages); a safety stop at 25 surfaces a broken detector as a detectable
// spec failure instead of an endless loop.
function sendRepeatCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    const attempts = messages.filter((message) => message.role === "tool").length;
    const lastTool = [...messages].reverse().find((message) => message.role === "tool");
    if (lastTool) {
        const text =
            typeof lastTool.content === "string"
                ? lastTool.content
                : JSON.stringify(lastTool.content);
        console.log(
            `[fake-llm][repeat] attempt=${attempts} lastToolResult=${String(text).slice(0, 400)}`,
        );
    }
    if (attempts >= 25) {
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: "repeat safety stop" } }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }
    const toolCallDelta = {
        choices: [
            {
                delta: {
                    tool_calls: [
                        {
                            index: 0,
                            id: `call-repeat-e2e-${attempts + 1}`,
                            type: "function",
                            function: {
                                name: "glob",
                                arguments: JSON.stringify({
                                    path: ".",
                                    pattern: "loop-guard-never-matches-*",
                                }),
                            },
                        },
                    ],
                },
                finish_reason: null,
            },
        ],
    };
    const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
    response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
    response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
    response.end("data: [DONE]\n\n");
}

// PLAN-294 M0 (mode: history-marker): pins the "no conversation memory" gap.
// The spec embeds a per-turn marker in the user message: XIHE-E2E-HIST <token>.
// The fake LLM scans the ENTIRE messages array (system + full history, exactly
// what the real provider would receive) for prior markers and echoes the
// findings — so a passing turn-2 assertion requires turn-1's marker to have
// reached the provider request. Under the current broken pipeline (no history
// into the LLM input), only the current turn's marker is ever visible and the
// spec's turn-2 expectation fails, which is precisely the M0 pin.
function sendHistoryMarkerCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        seen = [],
        current = [];
    for (const m of messages) {
        const text = typeof m.content === "string" ? m.content : "";
        const matches = text.matchAll(/XIHE-E2E-HIST ([A-Za-z0-9]+)/g);
        for (const match of matches) {
            // The last message is the current turn; everything before it is history.
            if (m === messages.at(-1)) current.push(match[1]);
            else seen.push(match[1]);
        }
    }
    const parts = [];
    if (seen.length === 0) parts.push("XIHE-HIST-SEEN: none");
    else parts.push(`XIHE-HIST-SEEN: ${seen.join(",")}`);
    if (current.length > 0) parts.push(`XIHE-HIST-CURRENT: ${current.join(",")}`);
    const chunks = [parts.join(" | ")];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0341 T2.2 (mode: overflow): deterministic CONTEXT_OVERFLOW probe.
// User message carries `XIHE-E2E-OVERFLOW`. Without a compacted SUM system
// message the fake provider refuses with context_length_exceeded; after CP
// force-compact + retry the SUM marker is present and the run succeeds.
function sendOverflowCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const text = typeof lastUser?.content === "string" ? lastUser.content : "";
    if (!text.includes("XIHE-E2E-OVERFLOW")) {
        response.writeHead(200, {
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-cache",
            Connection: "close",
        });
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "ok" } }] })}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }
    const hasCompactedSum = messages.some(
        (m) =>
            typeof m.content === "string" &&
            m.content.includes("Conversation summary of compacted history"),
    );
    if (!hasCompactedSum) {
        json(response, 400, {
            error: {
                message: `This model's maximum context length is 8192 tokens, however your messages resulted in ${messages.length * 1200} tokens.`,
                type: "invalid_request_error",
                param: "messages",
                code: "context_length_exceeded",
            },
        });
        return;
    }
    response.writeHead(200, {
        "Content-Type": "text/event-stream",
        "Cache-Control": "no-cache",
        Connection: "close",
    });
    const content = "OVERFLOW-RETRY-OK after compact SUM present";
    response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    response.end("data: [DONE]\n\n");
}

const server = createServer(async (request, response) => {
    // No keep-alive on this fixture. The CP pools upstream connections; when a pooled socket
    // outlives Node's default 5s keep-alive window the next dispatch reuses a connection the
    // server already closed and the CP reports `dispatch_transport_failed detail=Connection
    // reset`, which ends the run before the deterministic tool call (measured 2026-12-08:
    // approval lane flaked exactly this way). Closing per response removes the reuse race.
    response.setHeader("Connection", "close");
    const url = new URL(request.url ?? "/", `http://${request.headers.host}`);
    if (url.pathname === "/health") {
        json(response, 200, { status: "ok", mode });
        return;
    }

    if (
        mode === "spawn_agent" &&
        url.pathname === "/__test/spawn-child-state" &&
        request.method === "GET"
    ) {
        json(response, 200, { pending: pendingSpawnResponses.size });
        return;
    }
    if (
        mode === "spawn_agent" &&
        url.pathname === "/__test/release-spawn-child" &&
        request.method === "POST"
    ) {
        const pending = [...pendingSpawnResponses];
        for (const childResponse of pending) {
            pendingSpawnResponses.delete(childResponse);
            if (childResponse.destroyed || childResponse.writableEnded) continue;
            childResponse.write(
                `data: ${JSON.stringify({ choices: [{ delta: { content: "SPAWN_CHILD_DONE" } }] })}\n\n`,
            );
            childResponse.end("data: [DONE]\n\n");
        }
        json(response, 200, { released: pending.length });
        return;
    }

    const provider = providerFor(url.pathname);
    if (!provider) {
        json(response, 404, { error: "not found" });
        return;
    }

    if (!authorized(request, provider)) {
        json(response, 401, {
            error: { message: "invalid fake credentials", type: "invalid_request_error" },
        });
        return;
    }

    if (url.pathname.endsWith("/models") && request.method === "GET") {
        json(response, 200, {
            object: "list",
            data: providers[provider].models.map((id) => ({ id, object: "model" })),
        });
        return;
    }

    if (
        (url.pathname.endsWith("/chat/completions") || url.pathname.endsWith("/v1")) &&
        request.method === "POST"
    ) {
        let body;
        try {
            body = JSON.parse(await readBody(request));
        } catch {
            json(response, 400, { error: { message: "invalid JSON" } });
            return;
        }
        console.log(
            `[fake-llm] provider=${provider} endpoint=chat/completions model=${body.model ?? "unknown"}`,
        );
        await sendCompletion(response, provider, body);
        return;
    }

    json(response, 404, { error: "not found" });
});

server.listen(port, "127.0.0.1", () => {
    // port 0（自测用）时真实端口只有 listen 后才知道；固定端口下输出与原值一致。
    console.log(`[fake-llm] ready port=${server.address().port} mode=${mode}`);
});

function shutdown() {
    for (const childResponse of pendingSpawnResponses) childResponse.destroy();
    pendingSpawnResponses.clear();
    server.close(() => process.exit(0));
}

function sendSpawnAgentCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const lastUser = [...messages].reverse().find((message) => message.role === "user");
    const lastUserContent = typeof lastUser?.content === "string" ? lastUser.content : "";
    const childMatch = lastUserContent.match(/XIHE-E2E-SPAWN-CHILD\s+([A-Za-z0-9_-]+)/);
    if (childMatch) {
        pendingSpawnResponses.add(response);
        response.once("close", () => pendingSpawnResponses.delete(response));
        return;
    }

    const spawnMarker = "XIHE-E2E-SPAWN ";
    if (last.role !== "tool" && lastUserContent.includes(spawnMarker)) {
        const hasSpawnTool = (Array.isArray(requestBody.tools) ? requestBody.tools : []).some(
            (tool) => tool.name === "spawn_agent" || tool.function?.name === "spawn_agent",
        );
        if (!hasSpawnTool) {
            response.write(
                `data: ${JSON.stringify({ choices: [{ delta: { content: "SPAWN_TOOL_MISSING" } }] })}\n\n`,
            );
            response.end("data: [DONE]\n\n");
            return;
        }
        const token = lastUserContent
            .slice(lastUserContent.indexOf(spawnMarker) + spawnMarker.length)
            .trim()
            .split(/\s/, 1)[0];
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-spawn-agent-e2e-1",
                                type: "function",
                                function: {
                                    name: "spawn_agent",
                                    arguments: JSON.stringify({
                                        prompt: `XIHE-E2E-SPAWN-CHILD ${token}`,
                                    }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: {}, finish_reason: "tool_calls" }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    if (last.role === "tool") {
        const toolResult =
            typeof last.content === "string" ? last.content : JSON.stringify(last.content);
        const childDispatched = toolResult.includes("sessionId") && toolResult.includes("runId");
        const summary = childDispatched ? "child dispatched" : "child dispatch failed";
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: `SPAWN_PARENT_DONE ${summary}` } }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    response.write(
        `data: ${JSON.stringify({ choices: [{ delta: { content: "SPAWN_CHILD_READY" } }] })}\n\n`,
    );
    response.end("data: [DONE]\n\n");
}

// PLAN-0308 M1 收尾（mode: exec_command）：确定性的长命令 execute_command 工具调用，
// 供“三跳等待值 + 预算跑满”冒烟使用。spec 在用户消息里嵌入标记：
//   XIHE-E2E-EXEC <shell command> [--timeout <secs>]
// `--timeout` 透传给沙盒自身的单命令界（不传则用容器默认 30s —— 那是沙盒内层界，
// 不属于 PLAN-0308 的三跳预算模型；冒烟必须显式给出更长的界才能验证外层预算）。
function sendExecCommandCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const lastUserHasMarker =
        typeof lastUser?.content === "string" && lastUser.content.includes("XIHE-E2E-EXEC ");
    const followUp = last.role === "tool" || (last.role === "user" && !lastUserHasMarker);

    if (!followUp) {
        const text = typeof last.content === "string" ? last.content : "",
            marker = text.indexOf("XIHE-E2E-EXEC ");
        if (marker < 0) {
            sendApprovalCompletion(response, requestBody);
            return;
        }
        const rest = text.slice(marker + "XIHE-E2E-EXEC ".length).trim();
        const timeoutMatch = rest.match(/--timeout\s+(\d+)\s*$/);
        const command = (timeoutMatch ? rest.slice(0, timeoutMatch.index) : rest).trim(),
            args = { command };
        if (timeoutMatch) args.timeout = Number(timeoutMatch[1]);
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-exec-e2e-1",
                                type: "function",
                                function: {
                                    name: "execute_command",
                                    arguments: JSON.stringify(args),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    // PLAN-0342 T2.2: echo whether the tool message carried the injected
    // diagnostics block so the spec can prove the model-visible channel.
    const diagSeen = messages.some(
        (m) =>
            m?.role === "tool" &&
            typeof m.content === "string" &&
            m.content.includes("<diagnostics>"),
    );
    const chunks = ["Command completed. ", diagSeen ? "DIAG-VISIBLE" : "DIAG-ABSENT"];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0344 (mode: job): deterministic durable-job flow. The user message
// carries the XIHE-E2E-JOB marker; the first completion starts a background
// job that prints two lines and stays alive (>page TTL is irrelevant here),
// and the follow-up streams a plain answer so the run reaches done(success).
// The job card therefore survives the run and can be resumed/destroy-tested.
function sendJobCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const lastUserHasMarker =
        typeof lastUser?.content === "string" && lastUser.content.includes("XIHE-E2E-JOB");
    const followUp = last.role === "tool" || (last.role === "user" && !lastUserHasMarker);

    if (!followUp) {
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-job-e2e-1",
                                type: "function",
                                function: {
                                    name: "start_background_process",
                                    arguments: JSON.stringify({
                                        command: "echo job-line-1; echo job-line-2; sleep 120",
                                        timeout: 600,
                                    }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Background job started. ", "Resume its output from the job card."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0366 (mode: job-cancel): deterministic two-job flow for single-job cancel.
// The marker message emits TWO start_background_process calls in one completion
// (target A `cancel-target-a` + control B `keep-running-b`, each through the
// approval gate); the tool-result follow-up closes the run. A later user message
// without the marker streams a plain answer, proving the session continues
// after the cancel; the still-running B job must be unaffected.
function sendJobCancelCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const lastUserHasMarker =
        typeof lastUser?.content === "string" && lastUser.content.includes("XIHE-E2E-JOB-CANCEL");
    const followUp = last.role === "tool";

    if (!lastUserHasMarker) {
        const chunks = ["Session continues after cancel. ", "The other job is still running."];
        for (const content of chunks) {
            response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
        }
        response.end("data: [DONE]\n\n");
        return;
    }

    if (!followUp) {
        const toolCalls = [
            {
                index: 0,
                id: "call-job-cancel-a",
                type: "function",
                function: {
                    name: "start_background_process",
                    arguments: JSON.stringify({
                        command: "echo cancel-target-a; sleep 300",
                        timeout: 600,
                    }),
                },
            },
            {
                index: 1,
                id: "call-job-cancel-b",
                type: "function",
                function: {
                    name: "start_background_process",
                    arguments: JSON.stringify({
                        command: "echo keep-running-b; sleep 300",
                        timeout: 600,
                    }),
                },
            },
        ];
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { tool_calls: toolCalls }, finish_reason: null }] })}\n\n`,
        );
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: {}, finish_reason: "tool_calls" }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Two jobs started. ", "Cancel one from its job card."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0308 M1 收尾（mode: read_file）：非审批工具调用的最小确定性驱动。
// 用于隔离「审批后挂起」与「所有 MCP 工具调用都挂起」两类故障：
//   XIHE-E2E-READ <path>
function sendReadFileCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const lastUser = [...messages].reverse().find((m) => m.role === "user");
    const lastUserHasMarker =
        typeof lastUser?.content === "string" && lastUser.content.includes("XIHE-E2E-READ ");
    const followUp = last.role === "tool" || (last.role === "user" && !lastUserHasMarker);

    if (!followUp) {
        const text = typeof last.content === "string" ? last.content : "",
            marker = text.indexOf("XIHE-E2E-READ ");
        if (marker < 0) {
            sendApprovalCompletion(response, requestBody);
            return;
        }
        const path = text.slice(marker + "XIHE-E2E-READ ".length).trim();
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-read-e2e-1",
                                type: "function",
                                function: {
                                    name: "read_file",
                                    arguments: JSON.stringify({ path }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Read completed. ", "The file content was returned."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

// PLAN-0660 T5.23（mode: ask_user / chain 步）：确定性的 `ask_user` 工具调用。
//
// 与 read_file/write_file 同构：一轮里第一次请求发 tool_call，工具之后的续请求
// （last.role === "tool"）返回纯文本收尾。区别在阻塞语义：`ask_user` 会把整轮 run
// **停住**直到人类作答（T5.15 共享 human-wait 队列），所以这个 followUp 只会在
// 回答落库、CP 经 `/internal/v1/agent/user-question/respond` 把答案推回 Agent 之后出现
// ——正好是「作答 → agent 继续」的端到端断言点（T5.23 判据 V8）。
//
// 问题正文取同轮 user 消息里的 `XIHE-E2E-ASK <text>` 标记（无标记用固定追问兜底），
// 这样多个 spec 可在同一栈上按会话激活同一条链（`XIHE-E2E-CHAIN ask-user`）。
function sendAskUserCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};

    if (last.role !== "tool") {
        const lastUser = [...messages].reverse().find((m) => m.role === "user"),
            text = typeof lastUser?.content === "string" ? lastUser.content : "",
            marker = text.indexOf("XIHE-E2E-ASK "),
            question =
                marker >= 0 ? text.slice(marker + "XIHE-E2E-ASK ".length).trim() : "Continue?";
        const toolCallDelta = {
            choices: [
                {
                    delta: {
                        tool_calls: [
                            {
                                index: 0,
                                id: "call-ask-user-e2e-1",
                                type: "function",
                                function: {
                                    name: "ask_user",
                                    arguments: JSON.stringify({ question }),
                                },
                            },
                        ],
                    },
                    finish_reason: null,
                },
            ],
        };
        const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
        response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
        response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
        response.end("data: [DONE]\n\n");
        return;
    }

    const chunks = ["Answer received. ", "The question was answered by the user."];
    for (const content of chunks) {
        response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
    }
    response.end("data: [DONE]\n\n");
}

/**
 * task-724 C1 negative control: one deterministic tool call whose name is not
 * registered with the graph. The tool name is a stable marker the spec greps
 * for in `messages.tool_calls` and in checkpoint payloads.
 */
function sendUnregisteredSchemaCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};

    if (last.role === "tool") {
        // The invalid tool call has been answered with an error ToolMessage.
        // A well-behaved checkpoint saver latches here, so this marker only
        // proves the graph did not abort the in-memory run.
        response.write(
            `data: ${JSON.stringify({ choices: [{ delta: { content: "UNREGISTERED_SCHEMA_TOOL_RESULT_SEEN" } }] })}\n\n`,
        );
        response.end("data: [DONE]\n\n");
        return;
    }

    const toolCallDelta = {
        choices: [
            {
                delta: {
                    tool_calls: [
                        {
                            index: 0,
                            id: "call-unregistered-schema-e2e-1",
                            type: "function",
                            function: {
                                name: "xihe_e2e_unregistered_schema_probe",
                                arguments: JSON.stringify({ probe: "unregistered_schema" }),
                            },
                        },
                    ],
                },
                finish_reason: null,
            },
        ],
    };
    const finishDelta = { choices: [{ delta: {}, finish_reason: "tool_calls" }] };
    response.write(`data: ${JSON.stringify(toolCallDelta)}\n\n`);
    response.write(`data: ${JSON.stringify(finishDelta)}\n\n`);
    response.end("data: [DONE]\n\n");
}

process.once("SIGINT", shutdown);
process.once("SIGTERM", shutdown);
