/**
 * Host E2E watchdog and shutdown helpers (task-2106).
 *
 * The detached launcher already had a timeout, but it killed the process tree
 * and left the compose PostgreSQL project behind. The runner itself had no
 * timeout and its SIGINT/SIGTERM path awaited `cleanup()` without a deadline.
 *
 * This module keeps the decisions testable:
 * - one timer, no fixed sleep;
 * - one cleanup order (children -> listeners -> sandboxes -> PG -> data root);
 * - signal handling that always goes through the caller's bounded cleanup.
 */

export const WATCHDOG_EXIT_CODE = 124
export const SIGNAL_EXIT_CODE = 130
export const SECOND_SIGNAL_EXIT_CODE = 137

export type ShutdownReason = 'watchdog' | 'SIGINT' | 'SIGTERM' | 'error'

export const CLEANUP_STEPS = Object.freeze([
  'stop-runner-services',
  'reap-port-listeners',
  'remove-run-sandboxes',
  'postgres-down-volumes',
  'recycle-data-root',
  'probe-teardown-urls',
  'write-shutdown-state',
])

export function cleanupSequence(reason: ShutdownReason): readonly string[] {
  return [...CLEANUP_STEPS, `reason:${reason}`]
}

export function parseWatchdogMinutes(raw: string | number | null | undefined): number | null {
  if (raw === null || raw === undefined || String(raw).trim() === '') return null
  const minutes = Number(raw)
  if (!Number.isFinite(minutes) || minutes <= 0) {
    throw new Error(`--watchdog-min must be a positive number of minutes; got ${JSON.stringify(raw)}`)
  }
  if (minutes > 240) {
    throw new Error(`--watchdog-min must be <= 240; got ${minutes}`)
  }
  return minutes
}

export interface WatchdogHandle {
  arm(): boolean
  disarm(): void
  readonly fired: boolean
  readonly timeoutMs: number
}

/**
 * Arm exactly one unref'ed timer. A zero/negative timeout means "no watchdog"
 * and returns `arm() === false`; callers must treat that as a configuration
 * fact, not a silent pass.
 */
export function createWatchdog({
  timeoutMs,
  onTimeout,
  setTimeoutFn = setTimeout,
  clearTimeoutFn = clearTimeout,
}: {
  timeoutMs: number
  onTimeout: (info: { timeoutMs: number }) => void
  setTimeoutFn?: typeof setTimeout
  clearTimeoutFn?: typeof clearTimeout
}): WatchdogHandle {
  if (!Number.isFinite(timeoutMs) || timeoutMs < 0) {
    throw new Error(`watchdog timeout must be a non-negative finite number; got ${timeoutMs}`)
  }
  let timer: ReturnType<typeof setTimeout> | null = null
  let fired = false
  return {
    arm() {
      if (timeoutMs === 0 || timer !== null || fired) return false
      timer = setTimeoutFn(() => {
        fired = true
        timer = null
        onTimeout({ timeoutMs })
      }, timeoutMs)
      // A watchdog must never be the handle that keeps a successful run alive.
      ;(timer as { unref?: () => void }).unref?.()
      return true
    },
    disarm() {
      if (timer !== null) {
        clearTimeoutFn(timer)
        timer = null
      }
    },
    get fired() {
      return fired
    },
    get timeoutMs() {
      return timeoutMs
    },
  }
}

export interface SignalShutdownOptions {
  isPersistent: boolean
  cleanup: (reason: ShutdownReason) => Promise<void> | void
  exit: (code: number) => void
  forceExit?: (code: number) => void
  log?: (message: string) => void
  processRef?: Pick<NodeJS.Process, 'once' | 'on'>
  signals?: readonly NodeJS.Signals[]
}

/**
 * Install one-shot SIGINT/SIGTERM handling. The first signal runs the
 * caller's bounded cleanup; a second signal is an operator escalation and
 * exits immediately. Persistent stacks are deliberately left running: their
 * lifecycle belongs to `--teardown`.
 */
export function installSignalShutdown({
  isPersistent,
  cleanup,
  exit,
  forceExit = (code) => process.exit(code),
  log = () => {},
  processRef = process,
  signals = ['SIGINT', 'SIGTERM'],
}: SignalShutdownOptions): { dispose: () => void } {
  let running = false
  const handlers = new Map<NodeJS.Signals, () => void>()
  for (const signal of signals) {
    const handler = () => {
      if (running) {
        log(`[e2e-host] second ${signal}; forcing exit ${SECOND_SIGNAL_EXIT_CODE}`)
        forceExit(SECOND_SIGNAL_EXIT_CODE)
        return
      }
      running = true
      log(`[e2e-host] received ${signal}`)
      if (isPersistent) {
        log('[e2e-host] persistent stack left running; tear down with: node packages/xhkit/src/e2e-host.mts --teardown')
        exit(SIGNAL_EXIT_CODE)
        return
      }
      Promise.resolve(cleanup(signal as ShutdownReason))
        .catch((error) => {
          log(`[e2e-host] ${signal} cleanup failed: ${error instanceof Error ? error.message : String(error)}`)
        })
        .finally(() => exit(SIGNAL_EXIT_CODE))
    }
    handlers.set(signal, handler)
    processRef.once(signal, handler)
  }
  return {
    dispose() {
      for (const [signal, handler] of handlers) {
        const removable = processRef as { off?: (event: NodeJS.Signals, listener: () => void) => void }
        removable.off?.(signal, handler)
      }
      handlers.clear()
    },
  }
}

