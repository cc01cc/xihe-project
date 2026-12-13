/**
 * fake LLM 的 spawn/exec/job/read_file/ask_user 分支。
 *
 * <p>由 `fake-llm-server.mjs` 拆分而来。
 */
import { pendingSpawnResponses } from "./core.mjs";
import { sendApprovalCompletion } from "./completions-tools.mjs";
export function sendSpawnAgentCompletion(response, requestBody) {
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

// mode: exec_command — 确定性的长命令 execute_command 工具调用，
// 供“三跳等待值 + 预算跑满”冒烟使用。spec 在用户消息里嵌入标记：
//   XIHE-E2E-EXEC <shell command> [--timeout <secs>]
// `--timeout` 透传给沙盒自身的单命令界（不传则用容器默认 30s —— 那是沙盒内层界，
// 不属于三跳外层预算模型；冒烟必须显式给出更长的界才能验证外层预算）。
export function sendExecCommandCompletion(response, requestBody) {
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

    // echo whether the tool message carried the injected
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

// mode: job — deterministic durable-job flow. The user message
// carries the XIHE-E2E-JOB marker; the first completion starts a background
// job that prints two lines and stays alive (>page TTL is irrelevant here),
// and the follow-up streams a plain answer so the run reaches done(success).
// The job card therefore survives the run and can be resumed/destroy-tested.
export function sendJobCompletion(response, requestBody) {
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

// mode: job-cancel — deterministic two-job flow for single-job cancel.
// The marker message emits TWO start_background_process calls in one completion
// (target A `cancel-target-a` + control B `keep-running-b`, each through the
// approval gate); the tool-result follow-up closes the run. A later user message
// without the marker streams a plain answer, proving the session continues
// after the cancel; the still-running B job must be unaffected.
export function sendJobCancelCompletion(response, requestBody) {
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

// mode: read_file — 非审批工具调用的最小确定性驱动。
// 用于隔离「审批后挂起」与「所有 MCP 工具调用都挂起」两类故障：
//   XIHE-E2E-READ <path>
export function sendReadFileCompletion(response, requestBody) {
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

// mode: ask_user / chain 步 — 确定性的 `ask_user` 工具调用。
// 与 read_file/write_file 同构：一轮里第一次请求发 tool_call，工具之后的续请求
// （last.role === "tool"）返回纯文本收尾。区别在阻塞语义：`ask_user` 会把整轮 run
// **停住**直到人类作答（共享 human-wait 队列），所以这个 followUp 只会在
// 回答落库、CP 经 `/internal/v1/agent/user-question/respond` 把答案推回 Agent 之后出现
// ——正好是「作答 → agent 继续」的端到端断言点。
// 问题正文取同轮 user 消息里的 `XIHE-E2E-ASK <text>` 标记（无标记用固定追问兜底），
// 这样多个 spec 可在同一栈上按会话激活同一条链（`XIHE-E2E-CHAIN ask-user`）。
export function sendAskUserCompletion(response, requestBody) {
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
 * Negative control: one deterministic tool call whose name is not
 * registered with the graph. The tool name is a stable marker the spec greps
 * for in `messages.tool_calls` and in checkpoint payloads.
 */
export function sendUnregisteredSchemaCompletion(response, requestBody) {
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
