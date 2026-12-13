import type { ChatTransportAttempt } from "../../../types";
import { TRANSPORT_STAGES, type LiveTransportAttempt } from "../chat/transportLive";

/** 传输尝试的统一视图：durable 行与 live 镜像换成同一形状，面板只认这一种。 */
export interface TransportAttemptView {
    attemptId: string;
    seq: number;
    status: "running" | "terminal";
    outcome: string | null;
    errorCode: string | number | null;
    durationMs: number | null;
    firstChunkMs: number | null;
    chunkCount: number | null;
    uploadBytes: number | null;
    downloadBytes: number | null;
    startedAt: string;
    endedAt: string | null;
    stage: string | null;
    stageElapsedMs: number | null;
}

export function durableView(row: ChatTransportAttempt): TransportAttemptView {
    return {
        attemptId: row.attemptId,
        seq: row.seq,
        status: row.status,
        outcome: row.outcome,
        errorCode: row.errorCode,
        durationMs: row.durationMs,
        firstChunkMs: row.firstChunkMs,
        chunkCount: row.chunkCount,
        uploadBytes: row.uploadBytes,
        downloadBytes: row.downloadBytes,
        startedAt: row.startedAt,
        endedAt: row.endedAt,
        stage: row.lastProgressStage,
        stageElapsedMs: row.lastProgressElapsedMs,
    };
}

export function liveView(row: LiveTransportAttempt): TransportAttemptView {
    return {
        attemptId: row.attemptId,
        seq: row.seq,
        status: row.status,
        outcome: row.outcome,
        errorCode: row.errorCode,
        durationMs: row.durationMs,
        firstChunkMs: row.firstChunkMs,
        chunkCount: row.chunkCount,
        uploadBytes: row.uploadBytes,
        downloadBytes: row.downloadBytes,
        startedAt: row.startedAt,
        endedAt: row.endedAt,
        stage: row.stage,
        stageElapsedMs: row.stageElapsedMs,
    };
}

/**
 * durable 行与 live 镜像合并成一份按 seq 排序的尝试列表。
 *
 * <p>取数后的 running 行落后于 live 镜像，所以 running 用镜像；terminal 行是权威投影
 * （精确指标、CP 部分对账），保留 durable。镜像里没有 durable 对应行的也补进来。</p>
 */
export function mergeAttemptRows(
    durableRows: readonly ChatTransportAttempt[],
    liveRows: readonly LiveTransportAttempt[],
): TransportAttemptView[] {
    const liveById = new Map(liveRows.map((row) => [row.attemptId, row]));
    const rows: TransportAttemptView[] = [];
    const seen = new Set<string>();
    for (const row of durableRows) {
        const live = liveById.get(row.attemptId);
        rows.push(live && row.status === "running" ? liveView(live) : durableView(row));
        seen.add(row.attemptId);
    }
    for (const live of liveById.values()) {
        if (!seen.has(live.attemptId)) rows.push(liveView(live));
    }
    rows.sort((left, right) => left.seq - right.seq);
    return rows;
}

/** 传输阶段表的单元格（缺一次尝试时整列显示 `—`）。 */
export function stageCellsFor(
    attempt: TransportAttemptView | null,
    formatMs: (value: number | null) => string,
    formatStartedAt: (value: string) => string,
) {
    return TRANSPORT_STAGES.map((stage) => {
        let value = "—";
        if (attempt) {
            if (stage === "attempt_started") value = formatStartedAt(attempt.startedAt);
            else if (stage === "first_chunk")
                value =
                    attempt.firstChunkMs !== null
                        ? formatMs(attempt.firstChunkMs)
                        : attempt.stage === "first_chunk"
                          ? formatMs(attempt.stageElapsedMs)
                          : "—";
            else if (stage === "streaming")
                value = attempt.stage === "streaming" ? formatMs(attempt.stageElapsedMs) : "—";
            else if (stage === "attempt_finished")
                value = attempt.status === "terminal" ? formatMs(attempt.durationMs) : "—";
        }
        return {
            stage,
            value,
            active: attempt?.status === "running" && attempt.stage === stage,
        };
    });
}
