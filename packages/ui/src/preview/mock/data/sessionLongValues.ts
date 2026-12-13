/**
 * 会话消息的「长值样本」夹具与 message() 构造器。
 *
 * <p>这些值专门给聊天面折行取证用（长路径 / 长日志 / 不可断长串 / 长 CJK 段）。
 * 与 `mockSessions` 主体分开：样本值本身是数据，不放在会话列表文件里。</p>
 */
import type { MockSessionMessageRow } from "./sessions";

export const DEEP_JAVA_PATH =
    "mock/main/packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/service/AgentPrincipalSkillBindingService.java";
export const DEEP_TS_PATH =
    "mock/main/packages/ui/src/features/workspace/chat/components/message/MessageToolCallCard.vue";
export const DEEP_LOG_PATH =
    "mock/main/.xihe-stacks/stack-1/logs/control-plane-2026-11-13T09-14-22.481Z-ingestion-pipeline.log";

/** 长日志行（log-or-code 桶）：时间戳 + 级别 + logger + 长消息，单行 200+ 字符。 */
export const LONG_LOG = [
    "2026-11-13T09:14:22.481Z ERROR 18422 --- [xihe-cp] [nio-12631-exec-7] c.c.p.x.c.chat.service.IngestionPipelineService : Failed to persist chunk batch for sessionId=c1f0c4d2-7b3e-4c55-8f10-5d2c9b000101 runId=e1f0c4d2-7b3e-4c55-8f10-5d2c9b000301 after 3 attempts; rolling back transaction and marking the Run partial",
    "2026-11-13T09:14:22.483Z  WARN 18422 --- [xihe-cp] [nio-12631-exec-7] c.c.p.x.cp.chat.store.DurableMessageStore : appendMessage rejected: context_events.sequence gap detected (expected=4182, actual=4185) for participantId=d1f0c4d2-7b3e-4c55-8f10-5d2c9b000402",
    '2026-11-13T09:14:22.490Z ERROR 18422 --- [xihe-cp] [nio-12631-exec-7] o.h.engine.jdbc.spi.SqlExceptionHelper : ERROR: duplicate key value violates unique constraint "uk_context_events_session_sequence" Detail: Key (session_id, sequence)=(c1f0c4d2-7b3e-4c55-8f10-5d2c9b000101, 4185) already exists.',
    "2026-11-13T09:14:22.512Z  INFO 18422 --- [xihe-cp] [nio-12631-exec-7] c.c.p.x.c.chat.service.ChatRunService : Run e1f0c4d2-7b3e-4c55-8f10-5d2c9b000301 transitioned RUNNING -> PARTIAL (terminalOutcome=partial, retryable=true); notifying 2 subscribers over SSE",
].join("\n");

/** 长代码行（code 桶）：单行 180+ 字符的 TypeScript。 */
export const LONG_CODE = [
    "export async function persistChunkBatch(sessionId: string, runId: string, chunks: ReadonlyArray<IngestionChunk>, options: PersistOptions = {}): Promise<PersistOutcome> {",
    "    const outcome = await durableMessageStore.appendWithinTransaction(sessionId, runId, chunks.map((chunk) => ({ sequence: chunk.sequence, payload: chunk.payload, participantId: options.participantId ?? DEFAULT_TO_PARTICIPANT })), { retry: options.retry ?? 3, backoffMs: options.backoffMs ?? 250 });",
    '    if (outcome.kind === "sequence-gap") return { kind: "partial", retryable: true, detail: outcome.detail };',
    '    return { kind: "committed", written: outcome.written, lastSequence: outcome.lastSequence };',
    "}",
].join("\n");

/** 超长不可断 token（path/URL 桶）：没有空格，必须靠容器折行。 */
export const UNBREAKABLE =
    "https://xihe.internal.example.com/workspaces/9f8e7d6c-5b4a-4321-8fed-cba987654321/sessions/c1f0c4d2-7b3e-4c55-8f10-5d2c9b000101/runs/e1f0c4d2-7b3e-4c55-8f10-5d2c9b000301/events?branchId=d1f0c4d2-7b3e-4c55-8f10-5d2c9b000201&sinceSequence=4182&includeToolCalls=true&format=jsonl";

export const LONG_CJK =
    "这一批改动把持久化路径从事务外挪进了事务内，因此序号缺口不会再被当成成功写入；但回滚之后运行态仍然停在部分完成，前端需要把这条消息渲染成中断态而不是失败态，否则用户会以为整轮对话都丢了，实际上前面已经落库的消息仍然可见，只是最后一段没有写完。";

export function message(
    sessionId: string,
    index: number,
    spec: {
        role: "USER" | "ASSISTANT";
        content: string;
        extra?: Partial<MockSessionMessageRow>;
    },
): MockSessionMessageRow {
    const { role, content, extra = {} } = spec;
    return {
        id: `f1f0c4d2-7b3e-4c55-8f10-5d2c9b0${String(index).padStart(5, "0")}`,
        sessionId,
        role,
        content,
        createdAt: `2026-11-13T09:${String(10 + index).padStart(2, "0")}:00.000Z`,
        attachments: [],
        participantId:
            role === "USER"
                ? "d1f0c4d2-7b3e-4c55-8f10-5d2c9b000401"
                : "d1f0c4d2-7b3e-4c55-8f10-5d2c9b000402",
        ...extra,
    };
}
