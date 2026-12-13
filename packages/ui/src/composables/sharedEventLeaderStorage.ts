/**
 * 共享事件 leader 的**存储锁**：记录读写、抖动、抢锁二次比对、续期、交还与降级。
 *
 * <p>从 `useSharedEventLeader.ts` 的控制器体内整段外移。**不放任何模块级状态**：nonce、
 * 抢锁令牌、storage 句柄、tabId 全部由控制器持有并经 ctx 注入 —— 锁的持有者身份仍是同一个
 * 控制器实例，两个标签页不会因为共享模块级变量而互相顶掉。</p>
 */
/** localStorage 的最小结构（与控制器内 `StorageLike` 同形，结构类型兼容）。 */
export interface StorageLike {
    getItem: (key: string) => string | null;
    setItem: (key: string, value: string) => void;
    removeItem: (key: string) => void;
}

/** storage 锁记录（与控制器内同形，结构类型兼容）。 */
export interface LeaderRecord {
    tabId: string;
    nonce: string;
    expiresAt: number;
}

interface StorageLockContext {
    log: { warn: (message: string, meta?: unknown) => void };
    tag: string;
    storage: StorageLike | null;
    storageKey: () => string;
    channelName: () => string;
    tabId: string;
    now: () => number;
    random: () => number;
    delay: (ms: number) => Promise<void>;
    ttlMs: number;
    skewMs: number;
    jitterMs: readonly [number, number];
    post: (message: unknown) => void;
    becomeLeader: (kind: "leader" | "storage-leader" | "degraded-local") => void;
    stepDown: (reason: "lost" | "closed" | "storage-lost") => void;
    newNonce: () => string;
    getNonce: () => string;
    setNonce: (value: string) => void;
    getAcquireToken: () => number;
    incAcquireToken: () => number;
}

export function useSharedEventLeaderStorage(ctx: StorageLockContext) {
    const {
        log,
        tag,
        storage,
        storageKey,
        channelName,
        tabId,
        now,
        random,
        delay,
        ttlMs,
        skewMs,
        jitterMs,
        post,
        becomeLeader,
        stepDown,
        newNonce,
        getNonce,
        setNonce,
        getAcquireToken,
        incAcquireToken,
    } = ctx;

    function releaseStorageLock() {
        const current = readRecord();
        if (current && current.nonce === getNonce()) {
            try {
                storage?.removeItem(storageKey());
            } catch (error) {
                log.warn(`${tag}_storage_remove_failed`, { error });
            }
        }
        post({ type: "leader-released" });
    }

    function readRecord(): LeaderRecord | null {
        if (!storage) {
            return null;
        }
        try {
            const raw = storage.getItem(storageKey());
            if (!raw) {
                return null;
            }
            const parsed = JSON.parse(raw) as Partial<LeaderRecord>;
            if (
                !parsed ||
                typeof parsed.nonce !== "string" ||
                typeof parsed.expiresAt !== "number"
            ) {
                return null;
            }
            return {
                tabId: String(parsed.tabId ?? ""),
                nonce: parsed.nonce,
                expiresAt: parsed.expiresAt,
            };
        } catch (error) {
            log.warn(`${tag}_storage_read_failed`, { error });
            return null;
        }
    }

    function writeRecord(expiresAt: number) {
        if (!storage) {
            return;
        }
        try {
            storage.setItem(
                storageKey(),
                JSON.stringify({ tabId, nonce: getNonce(), expiresAt } satisfies LeaderRecord),
            );
        } catch (error) {
            log.warn(`${tag}_storage_write_failed`, { error });
        }
    }

    function jitter(): number {
        const [min, max] = jitterMs;
        return min + Math.floor(random() * Math.max(1, max - min));
    }

    /**
     * storage 抢锁（design §2 的 7 步）：写自己的 nonce → 抖动 50–150ms → **二次比对**
     * （只认"读回来还是我的 nonce"）→ 成功才当 leader。抖动 + 二次比对是为了让两个同时
     * 判定过期的标签页不会双双当选（localStorage 没有 CAS）。
     */
    async function acquireStorageLock(): Promise<boolean> {
        const token = incAcquireToken();
        const existing = readRecord();
        if (existing && existing.expiresAt > now() + skewMs) {
            return false;
        }
        setNonce(newNonce());
        writeRecord(now() + ttlMs);
        await delay(jitter());
        const after = readRecord();
        const won = after?.nonce === getNonce() && token === getAcquireToken();
        if (!won) {
            return false;
        }
        becomeLeader("storage-leader");
        return true;
    }

    function renewStorageLock() {
        const current = readRecord();
        if (current && current.nonce !== getNonce()) {
            stepDown("storage-lost");
            return;
        }
        writeRecord(now() + ttlMs);
    }

    function degradeLocal() {
        log.warn(`${tag}_degraded_local`, {
            channel: channelName(),
            reason: "no_web_locks_and_no_broadcast_channel",
        });
        becomeLeader("degraded-local");
    }

    return {
        acquireStorageLock,
        degradeLocal,
        jitter,
        readRecord,
        releaseStorageLock,
        renewStorageLock,
        writeRecord,
    };
}
