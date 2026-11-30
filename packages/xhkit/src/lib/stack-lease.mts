/**
 * PLAN-0694 T1.1/T1.2 — host 栈租约（P0 真相层）：**意图层**的唯一载体 + 字段交叉校验。
 *
 * 背景（`plans/PLAN-0694-XH-host-stack-lease/design.md` §方案设计）：同机多 instance 的故障域只有
 * 一个，三个旧信号会互相打架——`dev-stack-pids.json` 的 pid（佐证）、`kill(pid,0)`（佐证）、
 * `Get-NetTCPConnection` 的监听（事实）。本模块只负责**读写租约**、**逐字段核对租约**、**把三层
 * 信号合成一个 verdict**，不采集、不探活、不执行任何动作：采集归调用方（`dev-stack.mjs` 复用
 * `stack-orphan.mjs`），动作归 `dev-stack.mjs`。
 *
 * 分层与判据（事实层覆盖意图层）：
 *   intent  租约 —— 有人打算跑什么、记录时看到的事实快照是什么
 *   fact    调用方传入的 listeners（画像匹配的归 `own`，其余归 `external`）+ isAlive + cpVersion
 *   subst   `dev-stack-pids.json`（佐证层，不在本模块）
 *
 * verdict 四值（+ null）—— **只由事实（facts）决定，租约新鲜度不参与**（见下「冷暖是另一个维度」）：
 *   healthy  租约形状可用 + 期望端口全部由 own 持有 + 记录进程 alive + **全部事实字段交叉校验通过**
 *   stale    租约形状可用但不自洽：缺端口 / 无 own 监听 / 记录进程全死 / 字段核对不上
 *   orphan   租约形状可用 + 记录进程全死 + 本栈端口仍在听（画像匹配）
 *   ghost    无租约（文件缺失或损坏）+ 本栈端口仍在听（画像匹配）
 *   null     无租约且无 own 监听 = 该栈未运行；四值都不描述「什么都没发生」，
 *            强塞会制造误报，故显式返回 null，渲染层负责显示 `-`。
 *
 * 划界说明（design 表的「心跳过期」同时出现在 stale 与 ghost 的括号里，本实现按**租约文件是否
 * 存在且形状可用**划界）：形状可用 ⇒ 意图层成立；形状不可用才谈 ghost。
 *
 * **冷暖是另一个维度，不许污染 verdict**（2026-11-08 Lead 裁定，起因是第二类假信号）：
 * 心跳超 `DEFAULT_STALE_AFTER_MS`（10 min）单独表达为 `leaseState: 'live' | 'cold'`，语义是
 * 「这栈最近 10 分钟没人跑过一次 `status` 交叉核对」，**不是**「栈坏了」。实测反例：两个
 * `services_ready=4/4`、`factsOk=true` 的健康栈只因 `heartbeatAt` 超 TTL 被判 `verdict=stale`
 * ⇒ `dev-stack status` exit 1 ⇒ 任何「只认 exit 0」的自动化把健康栈当故障。所以：`cold` 只出
 * P3 提示，**不进 `reasons`、不改退出码、不拦 healthy**。
 *
 * 续租（`renewLease`）唯一合法来源是**真的做过一次全绿交叉核对**（`dev-stack status`）；不设
 * 守护进程定时续租——那会把「无人值守」这个信号本身擦掉（`cold` 必须能真实反映没人管）。
 *
 * **版本策略（2026-11-08 Lead 裁定，勿改）**：`isShapedLease` 对 `version` 是**严格等值**比较，
 * 读取侧不做 `[2,3]` 集合兼容 ⇒ 未来 bump 到 `LEASE_VERSION = 3` 时，现存 v2 租约会被判
 * `corrupt` ⇒ `status --all` 全报 `ghost` + exit 1。这是**响亮的拒绝**，正是期望行为（沉默的
 * 兼容比响亮的拒绝危险）；因此**引入 v3 时必须先放宽读取侧为集合判定**，否则一次版本号就把
 * 健康栈打成异常。task-75 给租约追加可选字段 `phase` 时据此**没有** bump 版本（见 `acquireLease`）。
 *
 * **字段可写不可自述**（PLAN-0694 P0 批 2 硬要求，来自批 1 结论「没人校验的字段等于注释」）：
 * - 写进租约的每个字段都必须在 `crossCheckLease()` 里被核对一次（pid↔alive、port↔bind+owner、
 *   heartbeatAt↔新鲜度、instanceId↔当前实例、cpVersion↔当前运行版本、releaseFailed↔残留端口）；
 * - 核对不了的字段**宁可不写**（`cpVersion` 未知时写 null，`pids` 只写观测到的服务）；
 * - 声明了但核不了 ⇒ `unverifiable`（拦 healthy）；根本没声明 ⇒ `skipped`（不拦）。
 *   「claims must be verifiable; absent claims are fine.」
 *
 * 契约（与 `stack-ports.mjs` 同款）：纯函数 + fs。不读环境变量、不探活、不起进程、不 kill、
 * 不 import `node:child_process`；坏数据一律**降级返回**，不抛给调用方（抛 = 让 status 整体崩）。
 */
import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

/**
 * 租约形状版本；字段增删必须同步 bump，读到别的版本按「不认识的租约」降级。
 *
 * v1 → v2（PLAN-0694 批 2）：`owner`/`pid` 两个自述字段换成可核对的 `instanceId`/`pids`
 * （每服务 `{launcher, listener}`），并补上 `projectRoot`/`cpVersion`。
 *
 * **v2 内追加了可选字段 `phase`，有意不 bump**：`isShapedLease` 用严格等值比版本，bump 会让
 * 所有**在跑的 v2 租约**立刻变 corrupt ⇒ `status` 全报 `ghost` + exit 1（两栈实测在跑）。
 * 这里的取舍是——追加字段且读取侧有确定缺省值（缺 `phase` = `started`）时，兼容成本低于
 * 「用一次版本号把健康栈打成 ghost」的成本。字段**删除/改语义**才必须 bump。
 */
export const LEASE_VERSION = 2;

/** 心跳超过这个时长未刷即视为过期（design §待裁 3 的建议默认值，10 min）。 */
export const DEFAULT_STALE_AFTER_MS = 10 * 60 * 1000;

/**
 * 租约相位（task-75）。租约回答「有人认领了这个栈」，`phase` 回答「认领到哪一步了」：
 * - `starting`：已认领、**正在起栈**（spawn 之前就写，`waitReady` 通过前一直是它）；
 * - `started`：起栈完成/认领在跑的栈（**缺省值**：旧租约没有该字段一律按它算）；
 * - `stopping`：正在停栈（kill 之前写），期间端口递减属预期。
 *
 * 存在的理由不是分类癖：实测启动头 40 秒（03:52:05 观测 `stack1=2/4`，租约 03:52:45 才写）里
 * 栈**既没就绪也没有租约**，10 分钟层的「端口不全」判活信号比启动过程慢半拍 ⇒ 必然误报。
 * 相位让「过渡中」这句话有据可依，而不是拿 `lease.exists` 当万能免报牌。
 */
export const LEASE_PHASES = Object.freeze(['starting', 'started', 'stopping']);

/** 相位缺省值：旧租约（无 `phase` 字段）按「已起栈」判——保守方向，宁可报 P1 也不免报。 */
export const DEFAULT_LEASE_PHASE = 'started';

/** 过渡相位（端口不全属预期、可降级报）：只有这两个值算「有人正在动这个栈」。 */
export const TRANSITION_PHASES = Object.freeze(['starting', 'stopping']);

const STACK_ID_RE = /^stack-(\d+)$/;

/** 核不了的核对项：不算 mismatch，但拦 healthy（声明了就得能验）。 */
const NON_BLOCKING_CODES = new Set(['ok', 'skipped', 'unverifiable', 'lease-cold']);

/**
 * **信息项**（task-586 / Lead 2026-11-14 裁 A）：不拦 healthy、不进 `mismatches`，但仍逐字段核对并打印。
 *
 * 目前只有 `cp-version-mismatch`：dev 期 CP 每次重建都换 build 戳，所以「租约声明的 commit ==
 * 现在跑的 commit」在活跃开发下**永远为假** ⇒ 一个恒真的阻塞项必然被绕过（`D-1410`）。
 * 它原本想防的「以为在测新代码，其实跑的是旧构建」改由 `cpBuild`（运行戳 vs HEAD）承担 ——
 * 那才是能区分真假且不会恒真的判据。
 */
export const INFORMATIONAL_CODES = new Set(['cp-version-mismatch']);

/**
 * 「租约已冷」的核对码：**信息项**，既不算 mismatch 也不拦 healthy。
 * 心跳过期只说明「这段时间没人做过交叉核对」，不是事实故障（见文件头「冷暖是另一个维度」）。
 */
const COLD_CODE = 'lease-cold';

/**
 * `stack-3` → `3`。目录名用槽位号而非 stackId，保证 `stack-1` 也是 `.xihe-stacks/1/`。
 * @param {string} stackId
 * @returns {number}
 */
export function stackSlotOf(stackId) {
  const match = STACK_ID_RE.exec(String(stackId ?? ''));
  if (!match) throw new TypeError(`stack-lease: 非法 stackId: ${JSON.stringify(stackId)}（期望 stack-<n>）`);
  return Number(match[1]);
}

/**
 * 租约路径：`<projectRoot>/.xihe-stacks/<n>/lease.json`。
 *
 * 有意**不复用** `deriveStack().logDir`：租约是状态不是日志，`stack-1` 的 logDir 是 `<root>/logs`
 * 而其它栈是 `<root>/.xihe-stacks/<n>/logs`，复用会让 stack-1 的租约落进日志目录、并与其余栈
 * 形成两套路径规则（design 决策 3）。
 *
 * @param {string} projectRoot 仓库根（调用方传入，本模块不猜 cwd）
 * @param {string} stackId 形如 `stack-2`
 * @returns {string} 绝对路径
 */
export function leasePath(projectRoot, stackId) {
  return resolve(projectRoot, '.xihe-stacks', String(stackSlotOf(stackId)), 'lease.json');
}

/** 路径比较键：Windows 大小写/分隔符不敏感，先归一化再比，避免 `H:\x` vs `h:/x` 假 mismatch。 */
export function pathKey(value) {
  return String(value ?? '')
    .replaceAll('\\', '/')
    .replace(/\/+$/, '')
    .toLowerCase();
}

function isPlainObject(value) {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isPidOrNull(value) {
  return value === null || (Number.isInteger(value) && value > 0);
}

function isTimestamp(value) {
  return typeof value === 'string' && !Number.isNaN(Date.parse(value));
}

/**
 * 租约形状是否可用（版本 + 必需字段 + 端口/进程表类型）。
 * 形状不可用 ⇒ 意图层不存在 ⇒ 调用方降级为 `ghost`（端口在听）或 `null`（没在听）。
 * @param {unknown} lease
 * @returns {boolean}
 */
export function isShapedLease(lease) {
  if (!isPlainObject(lease)) return false;
  if (lease.version !== LEASE_VERSION) return false;
  if (typeof lease.instanceId !== 'string' || lease.instanceId === '') return false;
  if (typeof lease.projectRoot !== 'string' || lease.projectRoot === '') return false;
  if (typeof lease.stackId !== 'string' || lease.stackId === '') return false;
  if (lease.phase !== undefined && !LEASE_PHASES.includes(lease.phase)) return false;
  if (!isTimestamp(lease.startedAt) || !isTimestamp(lease.heartbeatAt)) return false;
  if (lease.cpVersion !== null && typeof lease.cpVersion !== 'string') return false;
  if (!isPlainObject(lease.ports) || Object.keys(lease.ports).length === 0) return false;
  if (!Object.values(lease.ports).every((port) => Number.isInteger(port) && port > 0)) return false;
  if (!isPlainObject(lease.pids)) return false;
  for (const entry of Object.values(lease.pids)) {
    if (!isPlainObject(entry)) return false;
    if (!isPidOrNull(entry.launcher ?? null) || !isPidOrNull(entry.listener ?? null)) return false;
  }
  if (lease.releaseFailed !== undefined) {
    const failed = lease.releaseFailed;
    if (!isPlainObject(failed) || !isTimestamp(failed.at) || !Array.isArray(failed.services)) return false;
  }
  return true;
}

/**
 * 读租约。**永不抛**：
 *   - 文件不存在 → `{lease: null, corrupt: false}`（正常的「没起过」）
 *   - JSON 坏了 / 形状不对 / 版本不认识 → `{lease: null, corrupt: true}`（交调用方降级）
 *
 * @param {string} filePath `leasePath()` 的返回值
 * @returns {{lease: object|null, corrupt: boolean}}
 */
export function readLease(filePath) {
  let raw;
  try {
    raw = readFileSync(filePath, 'utf8');
  } catch (error) {
    if (error && error.code === 'ENOENT') return { lease: null, corrupt: false };
    if (error && error.code === 'EISDIR') return { lease: null, corrupt: true };
    return { lease: null, corrupt: true };
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return { lease: null, corrupt: true };
  }
  if (!isShapedLease(parsed)) return { lease: null, corrupt: true };
  return { lease: parsed, corrupt: false };
}

function writeLeaseAtomic(filePath, lease) {
  mkdirSync(dirname(filePath), { recursive: true });
  const temp = `${filePath}.tmp-${process.pid}`;
  writeFileSync(temp, `${JSON.stringify(lease, null, 2)}\n`, 'utf8');
  renameSync(temp, filePath);
}

/** 归一化 `pids` 入参：只保留服务→`{launcher, listener}`，值为 null 表示「没观测到」。 */
function normalizePids(pids) {
  if (!isPlainObject(pids)) return {};
  const out = {};
  for (const [service, entry] of Object.entries(pids)) {
    if (!isPlainObject(entry)) continue;
    out[service] = { launcher: entry.launcher ?? null, listener: entry.listener ?? null };
  }
  return out;
}

/**
 * 取得（或刷新）租约。幂等：已有**未过期**租约时保留首启 `startedAt`——重复 `start` 不得把
 * 「这栈起于何时」洗掉，否则租约年龄与回收判定全失真。
 *
 * 写进去的字段都是**声明**，`status` 会逐条核对（见 `crossCheckLease`）：
 *   `ports`  期望端口（声明）；`pids` 当时观测到的进程（声明）；`cpVersion` 当时的 CP 版本，
 *   **未知就不写 null**（不写 null 是因为 null 表示「没有声明」，比假装知道更安全）。
 *
 * @param {{projectRoot: string, stackId: string, ports: Record<string, number>,
 *          pids?: Record<string, {launcher?: number|null, listener?: number|null}>,
 *          instanceId: string, cpVersion?: string|null, phase?: string, now?: number,
 *          staleAfterMs?: number}} input
 * @returns {object} 写入的租约对象
 */
export function acquireLease({
  projectRoot,
  stackId,
  ports,
  pids = {},
  instanceId,
  cpVersion = null,
  phase = DEFAULT_LEASE_PHASE,
  now = Date.now(),
  staleAfterMs = DEFAULT_STALE_AFTER_MS,
} = {}) {
  if (!isPlainObject(ports) || Object.keys(ports).length === 0) {
    throw new TypeError('stack-lease: acquireLease 需要非空 ports');
  }
  if (!Object.values(ports).every((port) => Number.isInteger(port) && port > 0)) {
    throw new TypeError('stack-lease: acquireLease 的 ports 值必须是正整数端口');
  }
  if (typeof instanceId !== 'string' || instanceId === '') {
    throw new TypeError('stack-lease: acquireLease 需要非空 instanceId（租约必须能证明是谁写的）');
  }
  if (!LEASE_PHASES.includes(phase)) {
    throw new TypeError(`stack-lease: acquireLease 的 phase 非法: ${JSON.stringify(phase)}（期望 ${LEASE_PHASES.join('|')}）`);
  }
  const filePath = leasePath(projectRoot, stackId);
  const { lease: previous } = readLease(filePath);
  const previousFresh = previous !== null && now - Date.parse(previous.heartbeatAt) <= staleAfterMs;
  const lease = {
    version: LEASE_VERSION,
    instanceId,
    projectRoot: resolve(projectRoot),
    stackId,
    ports: { ...ports },
    pids: normalizePids(pids),
    cpVersion: typeof cpVersion === 'string' && cpVersion !== '' ? cpVersion : null,
    phase,
    startedAt: previousFresh ? previous.startedAt : new Date(now).toISOString(),
    heartbeatAt: new Date(now).toISOString(),
  };
  writeLeaseAtomic(filePath, lease);
  return lease;
}

/**
 * 读相位。**向后兼容**：旧租约没有 `phase` 字段 ⇒ `started`（保守方向，不免报）。
 * @param {object|null|undefined} lease
 * @returns {'starting'|'started'|'stopping'}
 */
export function leasePhase(lease) {
  const phase = lease?.phase;
  return LEASE_PHASES.includes(phase) ? phase : DEFAULT_LEASE_PHASE;
}

/**
 * 租约是否处于**过渡相位且心跳仍新鲜**——「有人正在动这个栈」的完整判据。
 *
 * 两个条件缺一不可，这是本函数存在的全部理由：
 *  1. `phase` 必须是 `starting`/`stopping`（`started` 或缺失 **不算**：起栈完成后端口不全
 *     = 服务启动后死了 = 真故障，必须继续报 P1）；
 *  2. 心跳必须新鲜（起栈失败留下的 `starting` 租约随心跳过期自动失效，不能变成永久免报牌）。
 *
 * @param {object|null} lease
 * @param {{now?: number, staleAfterMs?: number}} [options]
 * @returns {boolean}
 */
export function isTransitionLease(lease, { now = Date.now(), staleAfterMs = DEFAULT_STALE_AFTER_MS } = {}) {
  if (!isShapedLease(lease)) return false;
  if (!TRANSITION_PHASES.includes(leasePhase(lease))) return false;
  return now - Date.parse(lease.heartbeatAt) <= staleAfterMs;
}

/**
 * janitor 用的**逐项读数**：只把「租约怎么说 / 事实怎么答」摊平，不在这里决定能不能回收
 * （「可回收」是产品判断，归 `dev-stack.mjs`；回执里每条判据都要能单独复算）。
 *
 * @param {object|null|undefined} lease
 * @param {{now?: number, staleAfterMs?: number, isPidAlive?: (pid:number)=>boolean}} [options]
 * @returns {{shaped: boolean, phase: string, heartbeatAt: string|null, heartbeatAgeMs: number|null,
 *   heartbeatFresh: boolean, recordedPids: number[], alivePids: number[], pidAlive: boolean,
 *   claim: string|null, transition: boolean}}
 */
export function leaseStaleness(lease, { now = Date.now(), staleAfterMs = DEFAULT_STALE_AFTER_MS, isPidAlive = () => false } = {}) {
  const shaped = isShapedLease(lease);
  const heartbeatAt = shaped ? lease.heartbeatAt : null;
  const heartbeatMs = shaped ? Date.parse(lease.heartbeatAt) : null;
  const heartbeatAgeMs = Number.isFinite(heartbeatMs) ? Math.max(0, now - heartbeatMs) : null;
  const heartbeatFresh = heartbeatAgeMs !== null && heartbeatAgeMs <= staleAfterMs;
  const recordedPids = shaped
    ? [...new Set(
        Object.values(lease.pids ?? {})
          .flatMap((entry) => [entry?.launcher, entry?.listener])
          .filter((pid) => Number.isInteger(pid) && pid > 0),
      )]
    : [];
  const alivePids = recordedPids.filter((pid) => {
    try {
      return isPidAlive(pid) === true;
    } catch {
      return false;
    }
  });
  /* `who` / `owner` / `claimedBy` 不是租约 schema 的必填字段（`isShapedLease` 不拒多余键），
   * 但它们就是「有在办 lane 认领了这个栈」的人工标记：janitor 见到就跳过并点名，不去猜意图。 */
  const claim = shaped
    ? [lease.who, lease.owner, lease.claimedBy].find((value) => typeof value === 'string' && value.trim() !== '') ?? null
    : null;
  return {
    shaped,
    phase: shaped ? leasePhase(lease) : 'unknown',
    heartbeatAt,
    heartbeatAgeMs,
    heartbeatFresh,
    recordedPids,
    alivePids,
    pidAlive: alivePids.length > 0,
    claim: claim === null ? null : claim.trim(),
    transition: isTransitionLease(lease, { now, staleAfterMs }),
  };
}

/**
 * 改写相位（只动 `phase` + `heartbeatAt`，不动任何声明字段）。
 *
 * `stop` 在 kill 之前用它声明「我正在停」，避免停栈期间端口递减的几秒被读成「半起异常」。
 *
 * @param {{projectRoot: string, stackId: string, phase: string, now?: number}} input
 * @returns {{lease: object|null, updated: boolean}}
 */
export function setLeasePhase({ projectRoot, stackId, phase, now = Date.now() } = {}) {
  if (!LEASE_PHASES.includes(phase)) {
    throw new TypeError(`stack-lease: setLeasePhase 的 phase 非法: ${JSON.stringify(phase)}`);
  }
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, updated: false };
  const next = { ...lease, phase, heartbeatAt: new Date(now).toISOString() };
  writeLeaseAtomic(filePath, next);
  return { lease: next, updated: true };
}

/**
 * 刷新心跳（只动 `heartbeatAt`，不动任何声明字段——否则「刷新」会悄悄改事实快照）。
 * 没有租约或租约形状坏 → 不写、返回 `{lease: null, renewed: false}`。
 *
 * @param {{projectRoot: string, stackId: string, now?: number}} input
 * @returns {{lease: object|null, renewed: boolean}}
 */
export function renewLease({ projectRoot, stackId, now = Date.now() } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, renewed: false };
  const next = { ...lease, heartbeatAt: new Date(now).toISOString() };
  writeLeaseAtomic(filePath, next);
  return { lease: next, renewed: true };
}

/**
 * 标「释放失败」：`stop` 没能把端口全清掉时**保留**租约并打标，绝不静默删。
 *
 * 这个标记本身也是可核对的：`crossCheckLease` 会把 `releaseFailed` 记为 mismatch，
 * 并在 `status` 里提示「哪个服务还残留」。修好之后再 `release` 一次即恢复干净。
 *
 * @param {{projectRoot: string, stackId: string, services?: string[], reason?: string,
 *          now?: number}} input
 * @returns {{lease: object|null, marked: boolean}}
 */
export function markReleaseFailed({ projectRoot, stackId, services = [], reason = '', now = Date.now() } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, marked: false };
  const next = {
    ...lease,
    releaseFailed: { at: new Date(now).toISOString(), services: [...services], reason: String(reason) },
  };
  writeLeaseAtomic(filePath, next);
  return { lease: next, marked: true };
}

/**
 * 释放：只删 `lease.json`，不删目录、不删同目录其它文件（`stop` 之后 `gc` 仍要能看见残留日志）。
 *
 * @param {{projectRoot: string, stackId: string}} input
 * @returns {{removed: boolean}}
 */
export function releaseLease({ projectRoot, stackId } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease, corrupt } = readLease(filePath);
  if (lease === null && !corrupt) return { removed: false };
  rmSync(filePath, { force: true });
  return { removed: true };
}

function normalizeListeners(listeners) {
  const source = isPlainObject(listeners) ? listeners : {};
  const own = Array.isArray(source.own) ? source.own : [];
  const external = Array.isArray(source.external) ? source.external : [];
  const portsOf = (entries) =>
    [...new Set(entries.map((entry) => (Number.isFinite(entry?.port) ? entry.port : null)).filter((port) => port !== null))];
  return { own, external, ownPorts: portsOf(own).sort((a, b) => a - b), externalPorts: portsOf(external).sort((a, b) => a - b) };
}

/**
 * **逐字段核对租约**（PLAN-0694 批 2 的核心：不许字段自述）。
 *
 * 每个核对项都是「声明 vs 独立事实」，事实只来自 `facts`（由调用方采集，本函数不碰系统）：
 *   - `version` / `stackId` / `projectRoot` / `instanceId` —— 这份租约是不是**这个栈、这棵
 *     checkout、这个实例**写的（`instanceId` 即「owner」的可核对形态）；
 *   - `heartbeatAt` / `startedAt` —— 心跳新鲜度与时间顺序（自洽 + 不未来）；
 *   - `ports.<svc>` —— 声明端口是否等于当前 `deriveStack()` 的端口；
 *   - `ports.<svc>.bind` —— 该端口是否真的在听（bind 事实）；
 *   - `pids.<svc>` —— 记录的那一代进程是否还在（launcher/listener 死活 + 监听该端口的 pid 是不是
 *     记录的那个；**案例②：launcher 会 fork，pid 变了就是漂移**）。三项**合成一条**
 *     `lease-incarnation-stale`（task-586）：同一次重启下它们必然同时命中，按三条报会被读成三个故障；
 *   - `cpVersion` —— 记录的 CP 版本是否等于当前构建戳（声明了核不了 ⇒ `unverifiable`，拦 healthy）；
 *   - `releaseFailed` —— 上一次 stop 是否留了尾巴。
 *
 * @param {{lease: object|null, facts?: object}} input
 * @param {object} [input.facts]
 * @param {string} [input.facts.stackId]
 * @param {string} [input.facts.instanceId]
 * @param {string} [input.facts.projectRoot]
 * @param {Record<string, number>} [input.facts.expectedPorts]  当前 checkout 的 deriveStack().ports
 * @param {{own?: object[], external?: object[]}} [input.facts.listeners]
 * @param {(pid: number) => boolean} [input.facts.isAlive]  进程存活判定（调用方传 `processAlive`）
 * @param {string|null} [input.facts.cpVersion]  当前 CP 构建戳 commit
 * @param {number} [input.facts.now]
 * @param {number} [input.facts.staleAfterMs]
 * @returns {{checks: Array<{field: string, code: string, blocking: boolean, expected: any, actual: any}>,
 *           mismatches: Array<{field: string, code: string, expected: any, actual: any}>,
 *           unverifiable: string[], skipped: string[], allOk: boolean}}
 */
export function crossCheckLease({ lease = null, facts = {} } = {}) {
  const now = Number.isFinite(facts.now) ? facts.now : Date.now();
  const staleAfterMs = Number.isFinite(facts.staleAfterMs) ? facts.staleAfterMs : DEFAULT_STALE_AFTER_MS;
  const isAlive = typeof facts.isAlive === 'function' ? facts.isAlive : null;
  const listeners = normalizeListeners(facts.listeners);
  const listenerByPort = new Map();
  for (const entry of listeners.own) {
    if (Number.isFinite(entry?.port)) listenerByPort.set(entry.port, entry);
  }
  const checks = [];

  const record = (field, code, expected, actual) => {
    checks.push({ field, code, blocking: !NON_BLOCKING_CODES.has(code) && !INFORMATIONAL_CODES.has(code), expected, actual });
  };
  const expectEqual = (field, code, expected, actual) => record(field, expected === actual ? 'ok' : code, expected, actual);

  if (!isShapedLease(lease)) {
    record('shape', lease === null ? 'lease-missing' : 'lease-unusable', 'shaped-lease', lease === null ? null : 'unshaped');
    return finish();
  }

  expectEqual('version', 'version-mismatch', LEASE_VERSION, lease.version);
  expectEqual('stackId', 'stack-id-mismatch', facts.stackId ?? null, lease.stackId);
  expectEqual('projectRoot', 'project-root-mismatch', pathKey(facts.projectRoot ?? ''), pathKey(lease.projectRoot));
  expectEqual('instanceId', 'instance-mismatch', facts.instanceId ?? null, lease.instanceId);

  const heartbeatMs = Date.parse(lease.heartbeatAt);
  const ageMs = now - heartbeatMs;
  // 过期记 `lease-cold`（信息项）而不是 mismatch：它只表示「这段时间没人核对过」，不是故障。
  record('heartbeatAt', ageMs <= staleAfterMs ? 'ok' : COLD_CODE, `age<=${staleAfterMs}ms`, `${ageMs}ms`);
  record('startedAt', Date.parse(lease.startedAt) <= heartbeatMs ? 'ok' : 'started-at-order', `<=${lease.heartbeatAt}`, lease.startedAt);

  const expectedPorts = isPlainObject(facts.expectedPorts) ? facts.expectedPorts : null;
  for (const [service, port] of Object.entries(lease.ports)) {
    if (expectedPorts === null) record(`ports.${service}`, 'unverifiable', 'deriveStack()', port);
    else expectEqual(`ports.${service}`, 'port-declared-mismatch', expectedPorts[service] ?? null, port);

    const holder = listenerByPort.get(port);
    record(`ports.${service}.bind`, holder ? 'ok' : 'port-not-listening', `listen:${port}`, holder ? `pid:${holder.pid}` : 'silent');

    const declared = lease.pids?.[service];
    if (!declared) {
      // 没声明该服务的进程：不伪造一个 pass，也不当成不符（absent claims are fine）。
      record(`pids.${service}`, 'skipped', 'no-claim', null);
      continue;
    }
    // task-586（Lead 裁 A）：launcher 死 / listener 死 / 端口被别的 pid 占，这三件事在**同一次重启**下
    // 必然同时发生 ⇒ 过去报成 3 条 mismatch，读者按条数读成「3 个故障」。现在按**服务**合成一条
    // `lease-incarnation-stale`，把 old→new 写进 expected/actual：事实一个没少核，少的是同一件事数三遍。
    const launcherPid = declared.launcher ?? null;
    const listenerPid = declared.listener ?? null;
    if (launcherPid === null && listenerPid === null) {
      record(`pids.${service}`, 'skipped', 'no-claim', null);
      continue;
    }
    if (isAlive === null) {
      record(`pids.${service}`, 'unverifiable', 'alive:launcher|listener', 'no-liveness-probe');
      continue;
    }
    const describe = (pid) => (pid === null ? '-' : isAlive(pid) ? String(pid) : 'dead');
    const deadKinds = ['launcher', 'listener'].filter((kind) => {
      const pid = kind === 'launcher' ? launcherPid : listenerPid;
      return pid !== null && !isAlive(pid);
    });
    const drifted = listenerPid !== null && holder !== undefined && holder !== null && listenerPid !== holder.pid;
    const expectedText = `launcher:${launcherPid ?? '-'}/listener:${listenerPid ?? '-'}`;
    if (deadKinds.length === 0 && !drifted) {
      record(`pids.${service}`, 'ok', expectedText, expectedText);
      continue;
    }
    const actualListener = holder !== undefined && holder !== null ? String(holder.pid) : describe(listenerPid);
    record(`pids.${service}`, 'lease-incarnation-stale', expectedText, `launcher:${describe(launcherPid)}/listener:${actualListener}`);
  }

  if (lease.cpVersion === null) record('cpVersion', 'skipped', 'no-claim', null);
  else if (typeof facts.cpVersion !== 'string' || facts.cpVersion === '') record('cpVersion', 'unverifiable', lease.cpVersion, null);
  else expectEqual('cpVersion', 'cp-version-mismatch', lease.cpVersion, facts.cpVersion);

  if (lease.releaseFailed === undefined) record('releaseFailed', 'skipped', 'no-claim', null);
  else record('releaseFailed', 'release-failed', 'absent', `${lease.releaseFailed.at} ${lease.releaseFailed.services.join(',')}`);

  return finish();

  function finish() {
    const mismatches = checks
      .filter((check) => check.blocking)
      .map(({ field, code, expected, actual }) => ({ field, code, expected, actual }));
    return {
      checks,
      mismatches,
      unverifiable: checks.filter((check) => check.code === 'unverifiable').map((check) => check.field),
      skipped: checks.filter((check) => check.code === 'skipped').map((check) => check.field),
      // 全绿才算通过：`unverifiable`（声明了核不了）拦 healthy，`skipped`（压根没声明）与
      // `lease-cold`（冷暖是另一个维度）不拦。
      allOk: checks.every(
        (check) => check.code === 'ok' || check.code === 'skipped' || check.code === COLD_CODE || INFORMATIONAL_CODES.has(check.code),
      ),
    };
  }
}

/**
 * 把三层信号合成一个 verdict。**纯函数**：不读文件、不探活，所有事实由调用方传入。
 *
 * `listeners` 由调用方（`dev-stack.mjs`，画像沿用 `stack-orphan.mjs` 的 `SERVICE_OWNER`）先分类：
 *   `{ own: [{port, pid, service}], external: [{port, pid, cmdline}] }`
 * 只有 `own` 参与四值判定；`external` 只作附注（别人家的端口不归我们处置，也不该被 gc 建议清理）。
 *
 * `checks` 来自 `crossCheckLease()`：给了就必须全绿才可能 healthy —— 这是「字段可写不可自述」
 * 的落点（`unverifiable` 拦 healthy：声明了却核不了，等于没说）。
 *
 * @param {{lease: object|null, listeners?: {own?: object[], external?: object[]},
 *          pidAlive?: boolean, now?: number, staleAfterMs?: number, corrupt?: boolean,
 *          checks?: Array<{blocking: boolean}>}} input
 * @returns {{verdict: 'healthy'|'stale'|'orphan'|'ghost'|null, reasons: string[],
 *           ownPorts: number[], missingPorts: number[], externalPorts: number[],
 *           leaseFresh: boolean, leaseAgeMs: number|null, leaseState: 'live'|'cold'|null,
 *           fieldMismatches: string[]}}
 */
export function computeVerdict({
  lease = null,
  listeners = {},
  pidAlive = false,
  now = Date.now(),
  staleAfterMs = DEFAULT_STALE_AFTER_MS,
  corrupt = false,
  checks = null,
} = {}) {
  const { ownPorts, externalPorts } = normalizeListeners(listeners);
  const reasons = [];
  const leaseValid = isShapedLease(lease);
  const heartbeatMs = leaseValid ? Date.parse(lease.heartbeatAt) : null;
  const leaseAgeMs = heartbeatMs === null ? null : Math.max(0, now - heartbeatMs);
  const leaseFresh = leaseValid && leaseAgeMs <= staleAfterMs;
  // 冷暖（live/cold）与 verdict 是**两个维度**：cold = 最近一次交叉核对已超 TTL，不是故障。
  const leaseState = leaseValid ? (leaseFresh ? 'live' : 'cold') : null;
  const fieldMismatches = Array.isArray(checks)
    ? checks
        .filter(
          (check) =>
            check && check.code !== 'ok' && check.code !== 'skipped' && check.code !== COLD_CODE && !INFORMATIONAL_CODES.has(check.code),
        )
        .map((check) => check.code ?? 'mismatch')
    : [];
  const fieldsOk = fieldMismatches.length === 0;

  if (!leaseValid) reasons.push(corrupt ? 'lease-corrupt' : lease === null ? 'lease-missing' : 'lease-unusable');
  // 心跳过期**不**写进 reasons（那是 P3 提示的事，见文件头「冷暖是另一个维度」）。

  const expectedPorts = leaseValid ? [...new Set(Object.values(lease.ports))].sort((a, b) => a - b) : [];
  const missingPorts = expectedPorts.filter((port) => !ownPorts.includes(port));

  if (!leaseValid) {
    // 租约缺失/损坏：没有意图层可依据，端口仍被画像匹配进程持有 = 本栈遗留物。
    if (ownPorts.length > 0) {
      reasons.push(`own-listener-without-valid-lease:${ownPorts.join(',')}`);
      return finish('ghost');
    }
    reasons.push('no-own-listener');
    return finish(null);
  }

  if (!pidAlive) {
    reasons.push('lease-pid-dead');
    if (ownPorts.length > 0) {
      reasons.push(`own-listener-alive:${ownPorts.join(',')}`);
      return finish('orphan');
    }
    reasons.push('no-own-listener');
    return finish('stale');
  }

  // 心跳过期不再在此拦下：进程活 + 端口齐 + 字段核对通过 ⇒ healthy，只把 `leaseState` 标冷。
  // （旧实现在这里 `return finish('stale')`，导致健康长跑栈永久 stale + exit 1，且
  //  `refreshHeartbeat` 要求 healthy 才续租 ⇒ 自锁，永远冷。）
  if (ownPorts.length === 0) {
    reasons.push('no-own-listener');
    return finish('stale');
  }
  if (missingPorts.length > 0) {
    reasons.push(`ports-missing:${missingPorts.join(',')}`);
    return finish('stale');
  }
  if (!fieldsOk) {
    // 端口齐、进程活、心跳新，但某个声明字段核不上 ⇒ 不是 healthy（差哪条由 checks 指名）。
    reasons.push(`fields-mismatch:${[...new Set(fieldMismatches)].join(',')}`);
    return finish('stale');
  }
  reasons.push(`ports-own:${ownPorts.join(',')}`);
  if (Array.isArray(checks)) reasons.push('fields-verified');
  return finish('healthy');

  /** @param {'healthy'|'stale'|'orphan'|'ghost'|null} verdict */
  function finish(verdict) {
    if (externalPorts.length > 0) reasons.push(`external-ports:${externalPorts.join(',')}`);
    return {
      verdict,
      reasons,
      ownPorts,
      missingPorts,
      externalPorts,
      leaseFresh,
      leaseAgeMs,
      leaseState,
      fieldMismatches,
    };
  }
}

/** 目录级便利函数：读 `<projectRoot>/.xihe-stacks/<n>/lease.json`。 */
export function readStackLease(projectRoot, stackId) {
  return readLease(leasePath(projectRoot, stackId));
}

/** 租约目录（供 `gc` 列举用，不创建）。 */
export function leaseDir(projectRoot) {
  return resolve(projectRoot, '.xihe-stacks');
}
