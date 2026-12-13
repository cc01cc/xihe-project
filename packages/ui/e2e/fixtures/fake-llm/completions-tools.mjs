/**
 * fake LLM 的推理/审批/凭证/写文件/断点续跑/溢出分支。
 *
 * <p>由 `fake-llm-server.mjs` 拆分而来。
 */
import { json, writeDone, writeText, writeToolCall } from "./core.mjs";

export async function sendReasoningCompletion(response, segments) {
    for (const segment of segments) {
        writeText(response, segment.content);
        await new Promise((resolve) => setTimeout(resolve, 30));
    }
    writeDone(response);
}

// Deterministic approval flow: each new user turn requests the request_approval
// tool; the corresponding ToolMessage receives a plain answer so the run can
// reach done(success). Earlier tool results in chat history do not suppress a
// fresh approval request on a later user turn.
export function sendApprovalCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    const followUp = last.role === "tool";

    if (!followUp) {
        writeToolCall(response, "call-approval-e2e-1", "request_approval", {
            action: "delete file",
            details: "README.md",
        });
        writeDone(response);
        return;
    }

    const chunks = ["Approval received. ", "The requested action was approved by the user."];
    for (const content of chunks) {
        writeText(response, content);
    }
    writeDone(response);
}

// mode: credential_acquire — deterministic acquire_credential
// tool call. The spec embeds the target id in the user message:
// XIHE-E2E-ACQUIRE <credentialId> — the first turn issues the tool call; the
// tool-result follow-up answers with a fixed confirmation that never echoes the
// delivered value, so the spec can prove memory-only delivery (UI, history and
// durable surfaces stay value-free while the run completes successfully).
export function sendCredentialAcquireCompletion(response, requestBody) {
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
        writeToolCall(response, "call-acquire-credential-e2e-1", "acquire_credential", {
            credentialId,
        });
        writeDone(response);
        return;
    }
    const chunks = ["Acquired. ", "OK"];
    for (const content of chunks) {
        writeText(response, content);
    }
    writeDone(response);
}

// mode: write_file — deterministic write_file tool call for
// hermetic grant-hash + recovery specs. The spec embeds a marker in the user
// message: XIHE-E2E-WRITE <path> <content...>. The content is emitted verbatim
// so the approval preview exceeds the 500-char truncation bound and the
// post-approve FS readback can assert the FULL payload survived grant matching.
export function sendWriteFileCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {};
    // Conversation history (including old tool results) is part of every request,
    // so "any tool result present" does not identify the follow-up phase. The
    // user's marker is the phase signal instead: a fresh write_file request
    // carries a marker in the LAST user message.
    const lastUser = messages.toReversed().find((m) => m.role === "user");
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
        writeToolCall(response, "call-write-file-e2e-1", "write_file", { path, content });
        writeDone(response);
        return;
    }

    const chunks = ["Write completed. ", "The file was written after approval."];
    for (const content of chunks) {
        writeText(response, content);
    }
    writeDone(response);
}

// exact Host checkpoint-resume lane. The first provider turn emits
// one deterministic pending mutation call; after the matching ToolMessage is
// delivered, the follow-up returns fixed text and never echoes tool arguments.
export function sendCheckpointResumeCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [],
        last = messages.at(-1) ?? {},
        lastUser = messages.toReversed().find((message) => message.role === "user"),
        text = typeof lastUser?.content === "string" ? lastUser.content : "";
    if (last.role === "tool") {
        writeText(response, "Continuation completed.");
        writeDone(response);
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
        writeText(response, "No checkpoint test action.");
        writeDone(response);
        return;
    }

    writeToolCall(response, toolCall.id, toolCall.name, toolCall.arguments);
    writeDone(response);
}

// mode: repeat — emits the SAME glob tool call every turn
// so the observation window deterministically walks both tiers with one
// signature — 2nd identical attempt warns, 3rd/4th are refused without
// execution, 5th escalates to RUN_NO_PROGRESS. The attempt counter derives
// from prior tool messages (executed results and refusals both return as tool
// messages); a safety stop at 25 surfaces a broken detector as a detectable
// spec failure instead of an endless loop.
export function sendRepeatCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    const attempts = messages.filter((message) => message.role === "tool").length;
    const lastTool = messages.toReversed().find((message) => message.role === "tool");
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
        writeText(response, "repeat safety stop");
        writeDone(response);
        return;
    }
    writeToolCall(response, `call-repeat-e2e-${attempts + 1}`, "glob", {
        path: ".",
        pattern: "loop-guard-never-matches-*",
    });
    writeDone(response);
}

// mode: history-marker — pins the "no conversation memory" gap.
// The spec embeds a per-turn marker in the user message: XIHE-E2E-HIST <token>.
// The fake LLM scans the ENTIRE messages array (system + full history, exactly
// what the real provider would receive) for prior markers and echoes the
// findings — so a passing turn-2 assertion requires turn-1's marker to have
// reached the provider request. While the pipeline keeps prior turns out of the
// LLM input, only the current turn's marker is visible and the spec's turn-2
// expectation fails — that failure is the pin.
export function sendHistoryMarkerCompletion(response, requestBody) {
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
        writeText(response, content);
    }
    writeDone(response);
}

// mode: overflow — deterministic CONTEXT_OVERFLOW probe.
// User message carries `XIHE-E2E-OVERFLOW`. Without a compacted SUM system
// message the fake provider refuses with context_length_exceeded; after CP
// force-compact + retry the SUM marker is present and the run succeeds.
export function sendOverflowCompletion(response, requestBody) {
    const messages = Array.isArray(requestBody.messages) ? requestBody.messages : [];
    const lastUser = messages.toReversed().find((m) => m.role === "user");
    const text = typeof lastUser?.content === "string" ? lastUser.content : "";
    if (!text.includes("XIHE-E2E-OVERFLOW")) {
        response.writeHead(200, {
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-cache",
            Connection: "close",
        });
        writeText(response, "ok");
        writeDone(response);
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
    writeText(response, content);
    writeDone(response);
}
