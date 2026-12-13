/**
 * fake LLM 的通用 completion 与 scratchpad 隐私分支。
 *
 * <p>由 `fake-llm-server.mjs` 拆分而来。
 */
import { REASONING_MODE, composeReasoningStream } from "../reasoning-chunks.mjs";
import { mode, resolveChainMode } from "./core.mjs";
import {
    sendReasoningCompletion,
    sendApprovalCompletion,
    sendCredentialAcquireCompletion,
    sendWriteFileCompletion,
    sendCheckpointResumeCompletion,
    sendRepeatCompletion,
    sendHistoryMarkerCompletion,
    sendOverflowCompletion,
} from "./completions-tools.mjs";
import {
    sendSpawnAgentCompletion,
    sendExecCommandCompletion,
    sendJobCompletion,
    sendJobCancelCompletion,
    sendReadFileCompletion,
    sendAskUserCompletion,
    sendUnregisteredSchemaCompletion,
} from "./completions-jobs.mjs";
export async function sendCompletion(response, provider, requestBody) {
    // mode: overflow — must decide BEFORE the SSE preamble:
    // first attempt returns HTTP 400 context_length_exceeded (maps to Agent
    // CONTEXT_OVERFLOW); the post-compact retry (SUM present) streams success.
    if (mode === "overflow") {
        sendOverflowCompletion(response, requestBody);
        return;
    }

    // mode=chain: the scripted per-conversation mode overrides the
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

    // deterministic `ask_user` tool call (chain step `ask_user`).
    if (effectiveMode === "ask_user") {
        sendAskUserCompletion(response, requestBody);
        return;
    }

    // Negative control: a tool call whose name is not in the tool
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

    // transport telemetry categories (default/success mode,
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

    // reasoning 段落（`<think>…</think>` 内联载体，见 reasoning-chunks.mjs）。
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
    // echo the model so a spec can prove that the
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
                writeToolCall(response, `call-scratchpad-create-${write[1]}`, "scratchpad_create", {
                    title: `E2E notebook ${write[1]}`,
                    operationKey: `e2e-create-${write[1]}`,
                });
            } else {
                writeToolCall(
                    response,
                    `call-scratchpad-overview-${write[1]}`,
                    "scratchpad_overview",
                    {},
                );
            }
        } else if (
            scratchpadLastToolCallName(messages) === "scratchpad_overview" ||
            scratchpadLastToolCallName(messages) === "scratchpad_create"
        ) {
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
                writeToolCall(response, `call-scratchpad-create-${read[1]}`, "scratchpad_create", {
                    title: `E2E notebook ${read[1]}`,
                    operationKey: `e2e-create-${read[1]}`,
                });
            } else {
                writeToolCall(
                    response,
                    `call-scratchpad-read-overview-${read[1]}`,
                    "scratchpad_overview",
                    {},
                );
            }
        } else if (
            scratchpadLastToolCallName(messages) === "scratchpad_overview" ||
            scratchpadLastToolCallName(messages) === "scratchpad_create"
        ) {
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

export function writeText(response, content) {
    response.write(`data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`);
}

export function writeToolCall(response, id, name, args) {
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
 * 按 `composeReasoningStream` 的冻结段落表逐段下发（每段一个 delta，
 * 30ms 间隔），因此 reasoning 段落**确实是流式**到达的，而不是一次性整块。
 */
