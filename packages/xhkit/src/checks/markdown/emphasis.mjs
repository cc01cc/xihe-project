#!/usr/bin/env node
/**
 * packages/xhkit/src/checks/markdown/emphasis.mjs — Markdown 强调符（裸 `*` / `_`）检查器（零依赖）
 *
 * 背景（2026-11-09 台账渲染事故）：`internal/A03-xihe/docs/lead-decisions-ledger.md` 里两处
 * 裸星号（`xh-*.mjs`、`team_task_*`）没包反引号，被 Markdown 当强调起始符，渲染出跨段意外
 * 斜体，用户看到「整段变斜体」。用 `marked` 实测：修前 `<em>` 2 处、修后 0。
 *
 * 判据（逐行；fenced code block / 行内反引号 / HTML 注释 / 链接目标 / 转义符内一律不查）：
 *   0) **按 Markdown 块边界分组**（空行 / 标题 / 表格行 / 列表项各自成块），强调符只在块内配对。
 *      2026-11-09 校准（marked 地面真值）：把「连续行」当一个段落配对会跨表格行/列表项错配，
 *      造成 73% 误报 + 253→28 的漏报；块感知后与 marked 的 block 语义对齐。
 *   1) 单 `*` / `_`：只在「**块内成对** + **紧贴标识符/路径**」时报告（`xh-*.mjs` 事故类）；
 *      未成对的单字符 marked 恒按字面渲染（`count(*)` / `tool.*`），不报；
 *   2) 未配对 `**`：块内粗体定界符无法配对（页面会显示裸 `**`，属真 markup 破损）。
 *
 * task-46 精化（2026-11-17，marked@17.0.6 地面真值 199/199 一致，零依赖保持）：
 *   R1) 单 `*`/`_` 参与 use1 em 配对且伙伴也是单字符时，检查 em 跨度**外侧**是否真贴
 *       标识符/路径（glueOuter：句末 '.' 不算 glue，'*.png' 的 '.' 算）；两侧均非 glue ⇒
 *       合法斜体（*use the software* / _very_.）不报。伙伴是 `**` 残余（len>=2）⇒ runaway
 *       em（data-* / api-request-* 事故类）仍报；em 内有同字符其他命中 ⇒ 双星互配仍报。
 *   R2) `**` 被 flanking 配对全消费且块内全部 len2 `*` 均消费 ⇒ marked 渲染为嵌套 strong、
 *       无可见裸 `**`（D-1417 标题族），不报。块内尚有未消费 len2 `*` ⇒ 贪心配对可能掩盖
 *       真落单开符（bl-268 族），保守仍报。
 *   R3) `__` 从未参与配对 ⇒ GFM 恒字面渲染（__seek / __sceneReady 标识符），不报。
 *   影响：存量误报 85 条消除（plainlanguage.gov 镜像 76 合法 _斜体_ + skills 9）；
 *   事故类负例全保留（xh-*.mjs / verify-window runaway / registry 落单 ** 等 69 条真破损）。
 *
 * 基线（2026-11-09 校准后新增，治「新门禁一开即全红」）：
 *   `<repo>/.md-emphasis-baseline.json` 记录**既有命中**（file/line/col/char + 行内容指纹，随仓库提交）。
 *   命中在基线内 ⇒ 记为存量（不红，汇总单列 `存量 n`）；基线外新命中 ⇒ exit 1。
 *   `--update-baseline` 仅在显式 `--yes` 时重写基线（先打印新增/减少条数），其余情况 exit 2。
 *
 * 用法：
 *   node packages/xhkit/src/checks/markdown/emphasis.mjs [--path <file|dir>]... [--no-default]
 *        [--baseline <file>] [--update-baseline [--yes]] [--fix [--yes]] [--json]
 *   默认范围：docs/、internal/<项目>/docs/、.agents/skills/**（SKILL.md）、plans/<PLAN>/README.md；
 *   `--path` 可追加文件/目录（目录递归）；`--no-default` 只扫 --path 指定范围。
 *   **排除面**（task-282 / `D-1005 #4`）：`EXCLUDE_SCOPES` 命中的子树**不进默认扫描面**（只在
 *   `defaultScan()` 里过滤，**绝不作用于 `--path`**）；每次运行都在汇总行打印排除面 + 未计入的命中数，
 *   `--json` 增 `excluded:{scopes,files,hits}` ⇒ 「排除」必须可见，不许静默消失在分母里。
 *   `--fix`  只做「把落单的 `*`/`_` 包进反引号」这一种等价修复；默认只打印清单（exit 2），
 *            加 `--yes` 才写入。
 *   退出码：0 无基线外新命中；1 有基线外新命中；2 用法错误 / --fix 或 --update-baseline 待确认。
 *
 * 注意：不接 CI/钩子（是否接入由 Lead 后续决定）。
 */
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, relative, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { parse } from '../../../../devkit-core/src/kernel/index.mts'

const HERE = dirname(fileURLToPath(import.meta.url))
export const REPO_ROOT = resolve(HERE, '../../../../..')
/** 基线随仓库提交（不是 CI 缓存）：既有命中记录在案，清理时才有据可查 */
export const BASELINE_FILE = join(REPO_ROOT, '.md-emphasis-baseline.json')

const DEFAULT_SCOPES = [
  { dir: 'docs', match: (p) => p.endsWith('.md') },
  { dir: 'internal', match: (p) => /[/\\]internal[/\\][^/\\]+[/\\]docs[/\\].*\.md$/u.test(p) },
  { dir: '.agents/skills', match: (p) => p.endsWith('SKILL.md') },
  { dir: 'plans', match: (p) => /[/\\]plans[/\\][^/\\]+[/\\]README\.md$/u.test(p) },
]

/**
 * 排除面（task-282 / `D-1005 #4`）：**只作用于默认扫描面**（`defaultScan()`），
 * **绝不作用于 `--path`**。理由：显式 `--path <某目录>` 是「**我要审它**」的意思 ——
 * 排除若也吞 `--path`，`--no-default --path <排除面>` 这条「**排除 ≠ 删除/改**」的常驻证据链
 * 就永久失效（那 32 条再无任何办法单独审）。**别把过滤挪进 `collectExtra()`。**
 *
 * 排除**不许静默**：`main()` 每次运行都在汇总行打印 `排除面: <glob> ×N 文件（M 条命中未计入）`，
 * 且 `--json` 增 `excluded:{scopes,files,hits}` —— 「排除」必须在输出里可见，不是消失在分母里。
 *
 * 已知窄面（task-46 已修）：判据①对「闭合星号」恒成立（`GLUE_PREV` 对闭合 `*` 恒真 ⇒
 * 以字母结尾的合法斜体首发即报）。R1 用 em 外侧 glueOuter 精化解决（见文件头 task-46 段）；
 * 存量口径已按 marked 真值重算（202→69，lead 2026-11-17 批准）。
 */
export const EXCLUDE_SCOPES = [
  {
    glob: 'internal/A03-xihe/docs/evidence/tmp-rescue-20261111/**',
    // D-1005 #4：2026-11-11 `.tmp` 救生包是**冻结的历史副本、不是活文档**；
    // 其中 `xh/bad-sample.md` / `xh/bad-samepara.md` 本身就是**故意的坏样例**（改写 = 伪造抢救记录）。
    reason:
      'D-1005 #4：2026-11-11 .tmp 救生包 = 冻结的历史副本、非活文档（bad-sample / bad-samepara 本身是故意的坏样例，改写=伪造抢救记录）⇒ 不纳入强调门扫描面',
  },
]

/** glob（相对 repo root，支持 `**` 与 `*`）→ 正则；仅供默认扫描面过滤用 */
export function globToRegExp(glob) {
  const esc = glob
    .replace(/[.+^${}()|[\]\\]/gu, '\\$&')
    .replaceAll('**', '\u0000')
    .replaceAll('*', '[^/]*')
    .replaceAll('\u0000', '.*')
  return new RegExp(`^${esc}$`, 'u')
}

/** 该相对路径落在哪个排除 glob 里（未命中返回 null） */
export function excludeGlobOf(relPath) {
  const p = String(relPath).replaceAll('\\', '/')
  for (const scope of EXCLUDE_SCOPES) {
    if (globToRegExp(scope.glob).test(p)) return scope.glob
  }
  return null
}

const HELP = `用法：node packages/xhkit/src/checks/markdown/emphasis.mjs [--path <file|dir>]... [--no-default]
       [--baseline <file>] [--update-baseline [--yes]] [--fix [--yes]] [--json]

检查 Markdown 里会意外产生斜体/粗体的强调符（代码块与行内反引号之外；按块边界配对）：
  - 单 * / _：只在「块内成对 + 紧贴标识符/路径」时报告（xh-*.mjs / team_task_* 事故类）
  - 未配对 **：块内粗体定界符无法配对（页面显示裸 **）

默认范围：docs/、internal/<项目>/docs/、.agents/skills/**/SKILL.md、plans/<PLAN>/README.md
  排除面：EXCLUDE_SCOPES 命中的子树不进默认扫描（D-1005 #4，理由见源码）；--path 显式指定的仍照扫
  每次运行会在汇总行打印"排除面: <glob> ×N 文件（M 条命中未计入）"，--json 另有 excluded 段
  --path <p>          追加文件或目录（目录递归 .md），可重复
  --no-default        不扫默认范围，只扫 --path（配合 --path 做单目录验收）
  --baseline <f>      基线文件（默认 <repo>/.md-emphasis-baseline.json；相对 cwd 解析）
  --update-baseline   重写基线；必须配 --yes，否则只打印新增/减少条数并 exit 2
  --fix               只做「落单 * / _ 包进反引号」这一种等价修复；默认只打印清单，需 --yes 才写
  --yes               与 --fix / --update-baseline 搭配，确认写入
  --json              机器可读输出

基线语义：命中在基线内 ⇒ 存量（不红，汇总单列 存量 n）；基线外新命中 ⇒ exit 1。
退出码：0 无基线外新命中；1 有基线外新命中；2 用法错误 / --fix 待确认 / --update-baseline 待确认
`

// ---------------------------------------------------------------- masking
const FENCE_OPEN = /^\s{0,3}(`{3,}|~{3,})/u
const MASK = '\u0000' // 涂码占位：非空白、非词字符，避免破坏 `**`+反引号+`**` 的相邻性
const GLUE_PREV = /[A-Za-z0-9_.\-/\\]/u
const GLUE_NEXT = /[.\-/\\]/u

/**
 * 把一行里「不参与 Markdown 强调解析」的区间涂成空格（保留列号）：
 * fenced code、行内反引号、HTML 注释、转义符、列表符星号、*** 分割线、链接目标。
 * @returns {{text: string, fence: {char: string, len: number} | null, comment: boolean, frontmatter: boolean}}
 */
export function maskLine(line, state) {
  const chars = line.split('')
  const blank = (from, to) => {
    for (let i = from; i < to; i += 1) chars[i] = MASK
  }
  // 整行涂码用空格：保持「空行」语义（段落切分依赖 trim() 为空）
  const fill = (from, to) => {
    for (let i = from; i < to; i += 1) chars[i] = ' '
  }
  if (state.frontmatter) {
    fill(0, chars.length)
    if (/^---\s*$/u.test(line)) state.frontmatter = false
    return { text: chars.join(''), ...state }
  }
  if (state.line === 0 && /^---\s*$/u.test(line)) {
    state.frontmatter = true
    fill(0, chars.length)
    state.line += 1
    return { text: chars.join(''), ...state }
  }
  if (state.fence) {
    fill(0, chars.length)
    const close = line.match(/^\s{0,3}(`{3,}|~{3,})\s*$/u)
    if (close && close[1][0] === state.fence.char && close[1].length >= state.fence.len) state.fence = null
    state.line += 1
    return { text: chars.join(''), ...state }
  }
  const open = line.match(FENCE_OPEN)
  if (open) {
    fill(0, chars.length)
    state.fence = { char: open[1][0], len: open[1].length }
    state.line += 1
    return { text: chars.join(''), ...state }
  }
  // HTML 注释可跨行
  for (let i = 0; i < chars.length; i += 1) {
    if (state.comment) {
      const end = line.indexOf('-->', i)
      if (end < 0) {
        blank(i, chars.length)
        return { text: chars.join(''), ...state }
      }
      blank(i, end + 3)
      state.comment = false
      i = end + 2
      continue
    }
    if (line.startsWith('<!--', i)) {
      const end = line.indexOf('-->', i + 4)
      if (end < 0) {
        blank(i, chars.length)
        state.comment = true
        return { text: chars.join(''), ...state }
      }
      blank(i, end + 3)
      i = end + 2
    }
  }
  // 列表符：行首（可含 > 引用前缀）的 `*` 后跟空白 ⇒ 不是强调符
  const list = line.match(/^(\s{0,3}(?:>\s*)*)\*(\s+)/u)
  if (list) blank(list[1].length, list[1].length + 1)
  // 水平分割线：*** / * * * / ___ 等整行
  if (/^\s{0,3}(?:\*\s*){3,}$/u.test(line) || /^\s{0,3}(?:_\s*){3,}$/u.test(line)) {
    fill(0, chars.length)
  }
  // 行内反引号：成对的 N 个反引号包住到下一个同长反引号
  for (let i = 0; i < chars.length; i += 1) {
    if (chars[i] !== '`') continue
    let run = 0
    while (chars[i + run] === '`') run += 1
    let close = -1
    for (let j = i + run; j < chars.length; j += 1) {
      if (chars[j] !== '`') continue
      let r = 0
      while (chars[j + r] === '`') r += 1
      if (r === run) {
        close = j
        break
      }
      j += r - 1
    }
    if (close >= 0) {
      blank(i, close + run)
      i = close + run - 1
    } else {
      blank(i, i + run)
      i += run - 1
    }
  }
  // 链接/图片目标：](...)
  for (let i = 0; i < chars.length; i += 1) {
    if (chars[i] !== ']' || chars[i + 1] !== '(') continue
    let depth = 0
    let end = -1
    for (let j = i + 1; j < chars.length; j += 1) {
      if (chars[j] === '(') depth += 1
      else if (chars[j] === ')') {
        depth -= 1
        if (depth === 0) {
          end = j
          break
        }
      }
    }
    if (end >= 0) {
      blank(i + 1, end + 1)
      i = end
    }
  }
  // 转义：\* \_ \`
  for (let i = 0; i < chars.length - 1; i += 1) {
    if (chars[i] === '\\' && (line[i + 1] === '*' || line[i + 1] === '_' || line[i + 1] === '`')) {
      blank(i, i + 2)
      i += 1
    }
  }
  state.line += 1
  return { text: chars.join(''), ...state }
}

/** 整文件涂码：返回与行一一对应的 masked 文本 */
export function maskText(text) {
  const lines = text.split(/\r?\n/u)
  const state = { line: 0, fence: null, comment: false, frontmatter: false }
  return lines.map((line) => maskLine(line, state).text)
}

// ---------------------------------------------------------------- detection
const isSpace = (ch) => ch === undefined || /\s/u.test(ch)
const isPunct = (ch) => ch !== undefined && /[\p{P}\p{S}]/u.test(ch)

/** task-46 R1：标识符/路径 glue（不含句读点）——判「em 外侧是否贴着代码记号」用 */
const ID_GLUE = /[A-Za-z0-9_\-/\\]/u
/**
 * task-46 R1：em 跨度外侧字符是否构成「标识符/路径粘连」。
 * 与 GLUE_PREV 的区别：句末 '.'（后跟空白/标点/行尾）不算 glue —— *very_. 是合法斜体；
 * 而 '*.png' 的 '.' 后跟词字符 ⇒ 算 glue（事故类）。左侧 '.' 恒算（profile.* / xh-.* 形态）。
 */
function glueOuter(joined, idx, side) {
  const ch = joined[idx]
  if (ch === undefined) return false
  if (ID_GLUE.test(ch)) return true
  if (ch === '.') {
    if (side === 'L') return true
    const nx = joined[idx + 1]
    return nx !== undefined && !isSpace(nx) && !isPunct(nx)
  }
  return false
}

/**
 * 块内定界符配对（CommonMark 简化版 + marked 实测对齐）：
 *  - 按 flanking（左/右翼）判 canOpen/canClose；`_` 的词内豁免由 flanking 自然覆盖；
 *  - 定界符可被**部分消费**（`**x*` 里的 `**` 只被用掉一个星号），残余字符继续参与后续配对
 *    （2026-11-09 用 marked 实测 registry:415 行：残余 `**` 确实与更后面的 `*` 配成 em）；
 *  - 配对受近似 CommonMark rule of 3 约束。
 * 报告口径：
 *  - 单 `*` / `_`：紧贴标识符/路径且**参与配对**（含只与 `**` 残余配对）⇒ 会被当强调符
 *    （`xh-*.mjs` / `team_task_*` 事故类）；未参与配对 ⇒ marked 按字面渲染（count(*) / tool.*），不报；
 *  - `**`：块内仍有未消费字符 ⇒ 页面显示残余 `*` 或裸 `**`（真 markup 破损）。
 * @returns {Array<{line:number,col:number,char:string,reason:string}>}
 */
export function scanParagraph(items, hits) {
  const parts = items.map((it) => it.text)
  const joined = parts.join('\n')
  const lineStarts = []
  let offset = 0
  for (const part of parts) {
    lineStarts.push(offset)
    offset += part.length + 1
  }
  const posToLoc = (pos) => {
    let idx = 0
    while (idx + 1 < lineStarts.length && lineStarts[idx + 1] <= pos) idx += 1
    return { line: items[idx].no, col: pos - lineStarts[idx] + 1 }
  }
  const runs = []
  const re = /(\*+|_+)/gu
  let m
  while ((m = re.exec(joined)) !== null) {
    const char = m[1][0]
    const len = m[1].length
    const start = m.index
    const end = start + len
    const prev = joined[start - 1]
    const next = joined[end]
    const leftFlanking = !isSpace(next) && (!isPunct(next) || isSpace(prev) || isPunct(prev))
    const rightFlanking = !isSpace(prev) && (!isPunct(prev) || isSpace(next) || isPunct(next))
    const canOpen = char === '*' ? leftFlanking : leftFlanking && (!rightFlanking || isPunct(prev))
    const canClose = char === '*' ? rightFlanking : rightFlanking && (!leftFlanking || isPunct(next))
    runs.push({ char, len, start, end, canOpen, canClose, remaining: len, consumed: 0 })
  }
  const openers = []
  /** task-46：记录每次消费配对（R1/R2 精化需要知道「谁和谁配成 em/strong」） */
  const pairs = []
  for (const closer of runs) {
    if (closer.canClose) {
      while (closer.remaining > 0) {
        let pick = -1
        for (let k = openers.length - 1; k >= 0; k -= 1) {
          const open = openers[k]
          if (open.char !== closer.char || open.remaining <= 0) continue
          // rule of 3：仅当一侧同时可开可闭时才约束（CommonMark）
          if ((open.canClose || closer.canOpen) && (open.len + closer.len) % 3 === 0) {
            if (!(open.len % 3 === 0 && closer.len % 3 === 0)) continue
          }
          pick = k
          break
        }
        if (pick < 0) break
        const open = openers[pick]
        const use = open.remaining >= 2 && closer.remaining >= 2 ? 2 : 1
        open.remaining -= use
        closer.remaining -= use
        open.consumed += use
        closer.consumed += use
        pairs.push({ open, close: closer, use })
        if (open.remaining === 0) openers.splice(pick, 1)
      }
    }
    // 残余定界符继续当 opener：marked 实测会把「闭过一部分的 `**`」残余当作后续 opener
    if (closer.remaining > 0 && (closer.canOpen || closer.consumed > 0)) openers.push(closer)
  }
  // `**` 的等长贪心配对（忽略 flanking；2026-11-09 校准：与 marked 可见裸 `**` 计数最接近）
  const pairedExact = new Set()
  for (let i = 0; i < runs.length; i += 1) {
    const open = runs[i]
    if (open.len !== 2 || pairedExact.has(open.start)) continue
    if (isSpace(joined[open.end])) continue
    for (let j = i + 1; j < runs.length; j += 1) {
      const close = runs[j]
      if (close.len !== 2 || close.char !== open.char || pairedExact.has(close.start)) continue
      if (isSpace(joined[close.start - 1])) continue
      pairedExact.add(open.start)
      pairedExact.add(close.start)
      break
    }
  }
  // task-46 R2：块内全部 len2 `*` 定界符都被 flanking 配对消费 ⇒ 无可见裸 `**`（嵌套粗体被 marked 消费）
  const allStarDoubleConsumed = runs.filter((x) => x.len === 2 && x.char === '*').every((x) => x.consumed === 2)
  for (const r of runs) {
    const loc = posToLoc(r.start)
    const glue = GLUE_PREV.test(joined[r.start - 1] ?? '') || GLUE_NEXT.test(joined[r.end] ?? '')
    if (r.len === 1) {
      if (!glue) continue // 两侧不是标识符/路径：合法斜体 *text* / 字面符号
      const leftoverBefore = runs.some((o) => o !== r && o.char === r.char && o.len >= 2 && o.remaining > 0 && o.start < r.start)
      const leftoverAfter = runs.some((o) => o !== r && o.char === r.char && o.len >= 2 && o.remaining > 0 && o.start > r.start)
      // 参与配对（含只与 `**` 残余配对）：会被当强调符；未参与配对 ⇒ marked 按字面渲染，不报
      if (r.consumed === 0 && !(r.canClose && leftoverBefore) && !(r.canOpen && leftoverAfter)) continue
      // task-46 R1：参与 use1 em 配对且伙伴也是单字符 ⇒ 检查 em 外侧是否真贴标识符/路径。
      // 两侧外侧均非 glueOuter ⇒ 合法斜体（*use the software* / _very_.），不报；
      // 伙伴是 `**`/`***` 残余（len>=2）⇒ runaway em（data-* / api-request-* 事故类），仍报；
      // em 跨度内还有同字符的其他命中 ⇒ 双星互配事故（s0-*.log…*.png），仍报。
      const emPair = pairs.find((p) => p.use === 1 && (p.open === r || p.close === r))
      if (emPair) {
        const partner = emPair.open === r ? emPair.close : emPair.open
        if (partner.len === 1) {
          const glueL = glueOuter(joined, emPair.open.start - 1, 'L')
          const glueR = glueOuter(joined, emPair.close.end, 'R')
          if (!glueL && !glueR) {
            const innerOther = runs.some((o) => o !== r && o !== partner && o.char === r.char && o.len === 1 && o.consumed > 0 && o.start > emPair.open.start && o.start < emPair.close.end)
            if (!innerOther) continue
          }
        }
      }
      hits.push({
        file: null,
        line: loc.line,
        col: loc.col,
        char: r.char,
        reason: `裸单 \`${r.char}\`（块内成对且紧贴标识符/路径，会被当作强调符）`,
      })
    } else if (r.len === 2) {
      // `**` 用等长贪心配对（2026-11-09 校准：与 marked 的可见裸 `**` 计数最接近，103 vs 105）
      if (pairedExact.has(r.start)) continue
      // task-46 R2：flanking 配对已把本 `**` 全消费且块内无剩余 len2 `*` ⇒ marked 渲染为嵌套 strong，
      // 页面无可见裸 `**`（D-1417 标题族），不报。保守条件：只要块内还有任一未消费的 len2 `*`，
      // 贪心配对可能掩盖了真落单开符（bl-268 族），仍报。
      if (r.char === '*' && r.consumed === 2 && r.remaining === 0 && allStarDoubleConsumed) continue
      // task-46 R3：`__` 从未参与配对 ⇒ GFM 恒按字面渲染（__seek / __sceneReady 标识符），不报。
      if (r.char === '_' && r.consumed === 0) continue
      hits.push({ file: null, line: loc.line, col: loc.col, char: `${r.char}${r.char}`, reason: `未配对 \`${r.char}${r.char}\`` })
    }
    // len >= 3：`***`/`___` 三连符号不判（避免把「粗斜体」误报）
  }
  return hits
}

/** 检查一份 Markdown 文本；返回按行列排序的命中（含行内容指纹 fp，供基线比对） */
export function checkMarkdown(text, file = '<text>') {
  const rawLines = text.split(/\r?\n/u)
  const masked = maskText(text)
  const hits = []
  let para = []
  const flush = () => {
    if (para.length === 0) return
    scanParagraph(para, hits)
    para = []
  }
  for (let i = 0; i < masked.length; i += 1) {
    if (masked[i].trim() === '') {
      flush()
      continue
    }
    // 标题自成一块（当前不检查标题内的强调符）
    if (/^\s{0,3}#{1,6}\s/u.test(rawLines[i])) {
      flush()
      continue
    }
    // 表格行：每行独立配对（强调不能跨单元格/跨行）
    if (/^\s*\|/u.test(rawLines[i])) {
      flush()
      scanParagraph([{ no: i + 1, text: masked[i] }], hits)
      continue
    }
    // 列表项：每项独立配对；缩进续行归入同一项
    if (/^\s{0,3}(?:[-*+]|\d+\.)\s+/u.test(rawLines[i])) {
      flush()
      para.push({ no: i + 1, text: masked[i] })
      continue
    }
    para.push({ no: i + 1, text: masked[i] })
  }
  flush()
  hits.sort((a, b) => a.line - b.line || a.col - b.col)
  // task-150 规则①：词内 `__`（两侧都是单词字符）不构成 GFM 强调 ⇒ 不报。窄：只此形态。
  const isWordChar = (c) => /[\p{L}\p{N}_]/u.test(c ?? '')
  const kept1 = hits.filter((h) => {
    if (h.char !== '__') return true
    const line = rawLines[h.line - 1] ?? ''
    const left = line[h.col - 2] ?? ''
    const right = line[h.col + 1] ?? ''
    return !(isWordChar(left) && isWordChar(right))
  })
  return kept1.map((h) => ({
    ...h,
    file,
    fp: hitFingerprint(rawLines[h.line - 1] ?? '', h.char),
  }))
}

// ---------------------------------------------------------------- files & cli
/**
 * 默认扫描面 = `DEFAULT_SCOPES` 的并集 **减去** `EXCLUDE_SCOPES`（排除只在这里发生）。
 * @returns {{files: string[], excluded: {glob: string, files: string[]}[]}} files=进扫描面的绝对路径（排序去重）；excluded=被排除的文件（按 glob 分组，供「未计入」计数）
 */
export function defaultScan(root = REPO_ROOT) {
  const files = new Set()
  const excluded = new Map()
  for (const scope of DEFAULT_SCOPES) {
    const abs = join(root, scope.dir)
    if (!existsSync(abs)) continue
    walk(abs, (p) => {
      if (!scope.match(p)) return
      const absPath = resolve(p)
      const rel = relative(root, absPath).replaceAll('\\', '/')
      const hitGlob = excludeGlobOf(rel)
      if (hitGlob) {
        if (!excluded.has(hitGlob)) excluded.set(hitGlob, { scope: EXCLUDE_SCOPES.find((s) => s.glob === hitGlob), files: new Set() })
        excluded.get(hitGlob).files.add(absPath)
        return
      }
      files.add(absPath)
    })
  }
  return {
    files: [...files].sort(),
    excluded: [...excluded.entries()].map(([glob, v]) => ({ glob, reason: v.scope?.reason ?? '', files: [...v.files].sort() })),
  }
}

/** 兼容旧签名：只要默认扫描面的文件列表（排除面已生效） */
export function defaultFiles(root = REPO_ROOT) {
  return defaultScan(root).files
}

function walk(dir, onFile) {
  let entries
  try {
    entries = readdirSync(dir, { withFileTypes: true })
  } catch {
    return
  }
  for (const entry of entries) {
    if (entry.name === '.git' || entry.name === 'node_modules' || entry.name === '.worktrees') continue
    const p = join(dir, entry.name)
    if (entry.isDirectory()) walk(p, onFile)
    else if (entry.isFile()) onFile(p)
  }
}

function collectExtra(paths) {
  const out = []
  for (const raw of paths) {
    const abs = resolve(process.cwd(), raw)
    if (!existsSync(abs)) throw new Error(`--path 不存在: ${raw}`)
    const st = statSync(abs)
    if (st.isDirectory()) walk(abs, (p) => p.endsWith('.md') && out.push(resolve(p)))
    else if (st.isFile()) out.push(abs)
  }
  return out
}

export function parseArgs(argv) {
  const opts = {
    paths: [],
    selftest: false,
    fix: false,
    yes: false,
    json: false,
    help: false,
    noDefault: false,
    baseline: null,
    updateBaseline: false,
  }
  let values
  try {
    ({ values } = parse(argv, {
      strings: ['baseline', 'path'],
      booleans: ['fix', 'yes', 'json', 'selftest', 'help', 'update-baseline', 'no-default'],
      repeat: ['path'],
    }))
  } catch (error) {
    throw new Error(`未知参数: ${error.flag ?? error.message}`)
  }
  if (values.fix === true) opts.fix = true
  if (values.yes === true) opts.yes = true
  if (values.json === true) opts.json = true
  if (values.selftest === true) opts.selftest = true
  if (values.help === true) opts.help = true
  if (values['no-default'] === true) opts.noDefault = true
  if (values['update-baseline'] === true) opts.updateBaseline = true
  if (values.path !== undefined) opts.paths = (Array.isArray(values.path) ? values.path : [values.path]).map(String)
  if (values.baseline !== undefined) opts.baseline = String(values.baseline)
  return opts
}

export function formatHit(hit, root = REPO_ROOT) {
  const rel = relative(root, hit.file).replaceAll('\\', '/')
  return `${rel}:${hit.line}:${hit.col} ${hit.reason}`
}

/** 把落单符号包进反引号（只处理单字符命中），返回 {text, changed} */
export function applyFixes(text, hits) {
  const lines = text.split(/\r?\n/u)
  let changed = 0
  const byLine = new Map()
  for (const h of hits) {
    if (h.char.length !== 1) continue // ** 不自动修
    if (!byLine.has(h.line)) byLine.set(h.line, [])
    byLine.get(h.line).push(h)
  }
  for (const [lineNo, list] of byLine) {
    const idx = lineNo - 1
    if (idx < 0 || idx >= lines.length) continue
    let line = lines[idx]
    // 从右往左替换，避免列号漂移
    for (const h of [...list].sort((a, b) => b.col - a.col)) {
      const at = h.col - 1
      if (line[at] !== h.char) continue
      line = `${line.slice(0, at)}\`${h.char}\`${line.slice(at + 1)}`
      changed += 1
    }
    lines[idx] = line
  }
  return { text: lines.join('\n'), changed }
}

// ---------------------------------------------------------------- baseline
/** 基线条目指纹：字符 + 原始行内容（行内容变了 ⇒ 需人工重看） */
export function hitFingerprint(line, char) {
  return createHash('sha256').update(`${char}\u0000${line}`).digest('hex').slice(0, 16)
}

const entryKey = (e) => `${e.file}\u0000${e.line}\u0000${e.col}\u0000${e.char}\u0000${e.fp ?? ''}`

/** 读取基线；文件不存在 ⇒ 空基线（等同全部是新命中）；格式错误 ⇒ 抛错（不许静默放行） */
export function loadBaseline(file = BASELINE_FILE) {
  if (!existsSync(file)) return []
  let data
  try {
    data = JSON.parse(readFileSync(file, 'utf8'))
  } catch (err) {
    throw new Error(`基线文件无法解析: ${file}（${err.message}）`)
  }
  const entries = Array.isArray(data) ? data : data?.entries
  if (!Array.isArray(entries)) throw new Error(`基线文件格式不对（缺 entries 数组）: ${file}`)
  return entries.filter(
    (e) =>
      e &&
      typeof e.file === 'string' &&
      Number.isInteger(e.line) &&
      Number.isInteger(e.col) &&
      typeof e.char === 'string',
  )
}

/**
 * 把命中划分为「基线内（存量）」与「基线外（新）」；条目一对一消费，避免多处命中共用一条。
 * 匹配顺序：①精确 file+line+col+char；②file+col+char+fp（容忍上方插入/删除导致的行号漂移）。
 * @returns {{baselineHits: Array, newHits: Array, stale: Array}}
 */
export function partitionHits(hits, entries, toRel = (file) => file, { useOrd = true } = {}) {
  // task-145：键去「行/列」，改为「文件 + 字符 + 行内容指纹 + 出现序数」。位置一进键，
  // 命中点前插一个空格（改列）就会把同一处缺陷读成"1 新增 + 1 stale"（BL-588 实测量化）。
  // 序数 ord 不是排序：它保住「同一段文字被复制出第二处必须报红」这条底线；旧基线由
  // (file,char,fp) 分组内按 line/col 升序反推 ord ⇒ 无需重生成基线。
  const key = (file, char, fp) => `${file}\u0000${char}\u0000${fp ?? ''}`
  const pool = entries.map((e) => ({ ...e, used: false }))
  const groups = new Map()
  for (const e of [...pool].sort((a, b) => String(a.file).localeCompare(String(b.file)) || a.line - b.line || a.col - b.col)) {
    const k = key(e.file, e.char, e.fp)
    if (!groups.has(k)) groups.set(k, [])
    groups.get(k).push(e)
  }
  const baselineHits = []
  const newHits = []
  const driftHits = []
  const seen = new Map()
  for (const h of hits) {
    const rel = toRel(h.file)
    const k = key(rel, h.char, h.fp)
    const ord = seen.get(k) ?? 0
    seen.set(k, ord + 1)
    const bucket = groups.get(k) ?? []
    const entry = useOrd ? bucket[ord] : bucket.find((e) => !e.used)
    if (entry && !entry.used) {
      entry.used = true
      baselineHits.push(h)
      if (entry.line !== h.line || entry.col !== h.col) driftHits.push(h)
    } else {
      newHits.push(h)
    }
  }
  return { baselineHits, newHits, stale: pool.filter((e) => !e.used), driftHits }
}

/** 基线内容：当前全部命中（file/line/col/char/fp），按路径行列排序 */
export function baselineEntriesFromHits(hits, toRel = (file) => file) {
  return hits
    .map((h) => ({ file: toRel(h.file), line: h.line, col: h.col, char: h.char, fp: h.fp }))
    .sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line || a.col - b.col)
}

/** 对比旧基线：返回将写入的条目与新增/减少条数（不落盘） */
export function planBaseline(entries, hits, toRel = (file) => file) {
  const next = baselineEntriesFromHits(hits, toRel)
  const oldKeys = new Set(entries.map(entryKey))
  const nextKeys = new Set(next.map(entryKey))
  return {
    next,
    added: next.filter((e) => !oldKeys.has(entryKey(e))).length,
    removed: entries.filter((e) => !nextKeys.has(entryKey(e))).length,
  }
}

/** 写基线文件；返回 {total, added, removed} */
export function writeBaseline(file, hits, toRel = (file) => file, entries = null) {
  const old = entries ?? loadBaseline(file)
  const { next, added, removed } = planBaseline(old, hits, toRel)
  writeFileSync(
    file,
    `${JSON.stringify({ version: 1, generatedAt: new Date().toISOString(), entries: next }, null, 2)}\n`,
    'utf8',
  )
  return { total: next.length, added, removed }
}


/** task-146：自测五例，把「哪个属性承重」写死在代码里 */
export function runSelftest() {
  const entries = [{ file: 'a.md', line: 1, col: 2, char: '**', fp: 'fp1' }]
  const cases = []
  const p = (hits, o) => partitionHits(hits, entries, (f) => f, o)
  const c1 = p([{ file: 'a.md', line: 1, col: 5, char: '**', fp: 'fp1' }])
  cases.push({ name: '① 仅改列（col 2→5）⇒ 新增 0、drift 1', ok: c1.newHits.length === 0 && c1.driftHits.length === 1, detail: `new=${c1.newHits.length} drift=${c1.driftHits.length}` })
  const dup = [{ file: 'a.md', line: 1, col: 2, char: '**', fp: 'fp1' }, { file: 'a.md', line: 9, col: 2, char: '**', fp: 'fp1' }]
  const c2 = p(dup)
  cases.push({ name: '② 整行复制 ⇒ 新增 1（一对一消费拦下）', ok: c2.newHits.length === 1, detail: `new=${c2.newHits.length}` })
  const c3 = p([{ file: 'a.md', line: 1, col: 2, char: '**', fp: 'NEW' }])
  cases.push({ name: '③ 真新增（fp 不在基线）⇒ 新增 1', ok: c3.newHits.length === 1, detail: `new=${c3.newHits.length}` })
  const c4 = p(dup, { useOrd: false })
  cases.push({ name: '④ 去掉 ord ⇒ 仍然新增 1（承重的是消费逻辑，不是 ord）', ok: c4.newHits.length === 1, detail: `new=${c4.newHits.length}` })
  const c5 = p([{ file: 'a.md', line: 77, col: 9, char: '**', fp: 'fp1' }])
  cases.push({ name: '⑤ 位置整体位移 ⇒ 新增 0（键里没有行/列）', ok: c5.newHits.length === 0, detail: `new=${c5.newHits.length} drift=${c5.driftHits.length}` })
  // === task-149：检测器期望行为五例（⑥⑦ 已由 task-46 R1/R3 实现转正；⑧ 反引号豁免本就通过）===
  const md = (t) => { const r = checkMarkdown(t, 'case.md'); return Array.isArray(r) ? r : (r.hits ?? []) }
  const c6 = md('- 且 V13__config_legacy_key_cleanup.sql:43-46 明确「仅保留 theme/language」\n')
  const c7 = md('- 原文 *never fails; use --enforce manually*）\n')
  const c8 = md('| `check:event-keys` | 面 `packages/ui/**` 是单写者面 |\n')
  const c9 = md('- 该工作区），且这是 workspace 分支唯一的原子**。\n')
  const c10 = md('- a*b 与 c*d（同一行两个真悬空单星号，星号总数 2 = 偶数）\n')
  cases.push({ name: '⑥ 词内 __（文件名内）⇒ 不报（task-46 R3 已实现）', ok: c6.length === 0, detail: 'hits=' + c6.length })
  cases.push({ name: '⑦ 同行成对 *…*（合法斜体）⇒ 不报（task-46 R1 已实现）', ok: c7.length === 0, detail: 'hits=' + c7.length })
  cases.push({ name: '⑧ 反引号内 **（glob）⇒ 期望不报（当前 FAIL=待办）', ok: c8.length === 0, detail: 'hits=' + c8.length })
  cases.push({ name: '⑨ 真悬空 ** ⇒ 必须仍报', ok: c9.length >= 1, detail: 'hits=' + c9.length })
  cases.push({ name: '⑩ 同一行两个悬空单 *（星号总数偶数）⇒ 必须仍报', ok: c10.length >= 2, detail: 'hits=' + c10.length })
  cases.push({ name: '⑪ a*b 与 c*d（同行两个粘字星号）⇒ 疑似候选 2 条且 hits 仍 2', ok: suspectItalicOfText('- a*b 与 c*d').length === 2 && checkMarkdown('- a*b 与 c*d', 'c11.md').length === 2, detail: 'suspect=' + suspectItalicOfText('- a*b 与 c*d').length + ' hits=' + checkMarkdown('- a*b 与 c*d', 'c11.md').length })
  cases.push({ name: '⑫ *x*（真斜体）⇒ 疑似候选 0 条', ok: suspectItalicOfText('*x*').length === 0, detail: 'suspect=' + suspectItalicOfText('*x*').length })
  // === task-46：R1/R2/R3 精化正负例（marked@17.0.6 地面真值校准，2026-11-17）===
  const c17 = md('授权动词是 *use the software*（为创作而使用）。')
  cases.push({ name: '⑰ R1 合法斜体（外侧空格+中文标点）⇒ 不报', ok: c17.length === 0, detail: 'hits=' + c17.length })
  const c18 = md('modifiers like _absolutely_, _actually_, and _very_. But if you look closely')
  cases.push({ name: '⑱ R1 合法 _斜体_ 序列含句末闭合 ⇒ 不报', ok: c18.length === 0, detail: 'hits=' + c18.length })
  const c19 = md('- **证据**：dir/（a.md、s0-*.log/json、b.log、rsi/{steps.json,*.png} 等）。')
  cases.push({ name: '⑲ R1 runaway em（glob 双星互配 s0-*…*.png）⇒ 仍报 2', ok: c19.length === 2, detail: 'hits=' + c19.length })
  const c20 = md('| **HyperFrames（HTML + data-* 时序 → MP4）** | Agent 写 HTML |')
  cases.push({ name: '⑳ R1 glob 与 ** 残余互配（data-*）⇒ 仍报', ok: c20.length >= 1, detail: 'hits=' + c20.length })
  const c21 = md('**D-1417（用户纠正措辞：**执行者 / 决策 / 强制点** 三者不可混称；status: 已改）**：**① 用户原话**：「x」')
  cases.push({ name: '㉑ R2 嵌套粗体被 marked 消费（无可见裸 **）⇒ 不报', ok: c21.length === 0, detail: 'hits=' + c21.length })
  const c22 = md('- [BL-268](#bl-268) — **权限原子判定在缺参时抛 NPE（500）而非 fail-closed（P1 **已修**（`6e233979`')
  cases.push({ name: '㉒ R2 保守：块内有未消费 len2 *（真落单开符被贪心掩盖）⇒ 仍报', ok: c22.length >= 1, detail: 'hits=' + c22.length })
  const c23 = md('| __seek 自动降级注入 | EAC | S | 自动化 |')
  cases.push({ name: '㉓ R3 字面 __ 标识符（表格内）⇒ 不报', ok: c23.length === 0, detail: 'hits=' + c23.length })
  const c24 = md('- 语境：__seek(t)+__sceneDuration+__sceneId、禁 keyframes')
  cases.push({ name: '㉔ R3 字面 __ 标识符（列表内多个）⇒ 不报', ok: c24.length === 0, detail: 'hits=' + c24.length })
  const c25 = md('改动落在 xh-*.mjs 与 team_task_* 上')
  cases.push({ name: '㉕ 事故类负例不退化（xh-*.mjs / team_task_*）⇒ 仍报 2', ok: c25.length === 2, detail: 'hits=' + c25.length })
  const c26 = md('| BL-249 | **Agent 配置懒加载 | 未闭环 | [跳转](details/bl-241-268.md#bl-249) |')
  cases.push({ name: '㉖ 落单 ** 开符（表格单元格无闭合）⇒ 仍报', ok: c26.length === 1, detail: 'hits=' + c26.length })
  // === task-282：排除面四例（⑮ 就是「排除 ≠ 删除/改」的常驻证据链，别删）===
  const g1 = Boolean(excludeGlobOf('internal/A03-xihe/docs/evidence/tmp-rescue-20261111/README.md'))
  const g2 = Boolean(excludeGlobOf('internal/A03-xihe/docs/evidence/tmp-rescue-20261111-other/x.md'))
  const g3 = Boolean(excludeGlobOf('internal/A03-xihe/docs/l2-window-protocol.md'))
  cases.push({ name: '⑬ 排除 glob 只命中救生包子树（同前缀目录 / 普通文档不命中）', ok: g1 && !g2 && !g3, detail: `子树=${g1} 同前缀=${g2} 普通=${g3}` })
  const tmpRoot = mkdtempSync(join(tmpdir(), 'md-emphasis-exclude-'))
  try {
    const badDir = join(tmpRoot, 'internal', 'A03-xihe', 'docs', 'evidence', 'tmp-rescue-20261111')
    mkdirSync(badDir, { recursive: true })
    const badFile = join(badDir, 'bad-sample.md')
    writeFileSync(badFile, '- a*b 与 c*d（同一行两个真悬空单星号）\n', 'utf8')
    mkdirSync(join(tmpRoot, 'docs'), { recursive: true })
    writeFileSync(join(tmpRoot, 'docs', 'ok.md'), '# 无命中\n', 'utf8')
    const sc = defaultScan(tmpRoot)
    const exFiles = sc.excluded.reduce((n, e) => n + e.files.length, 0)
    cases.push({ name: '⑭ 默认扫描面排除该子树（1 文件进面 / 1 文件进排除面）', ok: sc.files.length === 1 && exFiles === 1, detail: `进面=${sc.files.length} 排除=${exFiles}` })
    const viaPath = collectExtra([badDir], tmpRoot)
    const viaHits = checkMarkdown(readFileSync(badFile, 'utf8'), badFile).length
    cases.push({ name: '⑮ --path 显式指向排除面 ⇒ 仍照扫（排除不吞 --path；排除≠删除/改）', ok: viaPath.length === 1 && viaHits >= 1, detail: `--path 收到=${viaPath.length} 命中=${viaHits}` })
  } finally {
    rmSync(tmpRoot, { recursive: true, force: true })
  }
  const rejectsExclude = (() => {
    try {
      parseArgs(['--exclude', 'x'])
      return false
    } catch (e) {
      return /未知参数/u.test(e.message)
    }
  })()
  cases.push({ name: '⑯ 未知参数 --exclude 仍被拒（CLI 契约不退化）', ok: rejectsExclude, detail: `抛错=${rejectsExclude}` })
  let pass = 0
  let pending = 0
  let failed = 0
  for (const c of cases) {
    if (c.pending) {
      pending += 1
      console.log(`PENDING ${c.name}  (${c.detail}) —— 期望行为未实现，已记录、不计失败`)
      continue
    }
    console.log(`${c.ok ? '✅' : '❌'} ${c.name}  (${c.detail})`)
    if (c.ok) pass += 1
    else failed += 1
  }
  const total = cases.length - pending
  console.log(`\n${failed === 0 ? '✅' : '❌'} 自测 ${pass}/${total} 通过（另有 PENDING ${pending} 例：已记录未实现）`)
  return failed === 0 ? 0 : 1
}

// task-194（D-1013 方案 B）：疑似"成对斜体"候选 —— 只做人工清单，不改判定、不影响 hits/exit。
// 判据：命中字符为 * 且该 * 左右都紧贴单词字符（真斜体 *x* 的开/闭星号至少一侧不是词字符）。
const isWordCharU = (c) => /[\p{L}\p{N}_]/u.test(c ?? '')
export function suspectItalicOfText(text) {
  const lines = text.split(/\r?\n/u)
  const hits = checkMarkdown(text, 'case.md')
  const arr = Array.isArray(hits) ? hits : (hits.hits ?? [])
  return arr.filter((h) => { const line = lines[h.line - 1] ?? ''; const idx = line[h.col - 1] === '*' ? h.col - 1 : h.col; return h.char === '*' && isWordCharU(line[idx - 1]) && isWordCharU(line[idx + 1]) }).map((h) => ({ line: h.line, col: h.col, char: h.char, snippet: (lines[h.line - 1] ?? '').trim().slice(0, 120) }))
}
export function suspectItalicOfFiles(byFile, subset, toRel = (f) => f) {
  const set = new Set(subset)
  const out = []
  for (const f of byFile) {
    const lines = f.text.split(/\r?\n/u)
    for (const h of f.hits) {
      if (!set.has(h)) continue
      if (h.char !== '*') continue
      const line = lines[h.line - 1] ?? ''
      const idx = line[h.col - 1] === '*' ? h.col - 1 : h.col
      if (isWordCharU(line[idx - 1]) && isWordCharU(line[idx + 1])) out.push({ file: toRel(f.file), line: h.line, col: h.col, snippet: line.trim().slice(0, 120), why: "星号两侧均紧贴单词字符 ⇒ 更像乘法/glob，不是成对斜体包裹" })
    }
  }
  return out
}

function main(argv) {
  let opts
  try {
    opts = parseArgs(argv)
  } catch (err) {
    process.stderr.write(`[check-md-emphasis] ${err.message}\n${HELP}`)
    return 2
  }
  if (opts.help) {
    process.stdout.write(HELP)
    return 0
  }
  const root = REPO_ROOT
  let files
  let scan = { files: [], excluded: [] }
  try {
    if (!opts.noDefault) scan = defaultScan(root)
    files = [...new Set([...scan.files, ...collectExtra(opts.paths)])].sort()
    if (files.length === 0) throw new Error('没有可扫描的文件（--no-default 时请给 --path）')
  } catch (err) {
    process.stderr.write(`[check-md-emphasis] ${err.message}\n`)
    return 2
  }
  const baselinePath = resolve(process.cwd(), opts.baseline ?? BASELINE_FILE)
  const displayPath = baselinePath.startsWith(root)
    ? relative(root, baselinePath).replaceAll('\\', '/')
    : baselinePath
  let entries
  try {
    entries = loadBaseline(baselinePath)
  } catch (err) {
    process.stderr.write(`[check-md-emphasis] ${err.message}\n`)
    return 2
  }
  const byFile = []
  const allHits = []
  for (const file of files) {
    const text = readFileSync(file, 'utf8')
    const hits = checkMarkdown(text, file)
    if (hits.length > 0) {
      byFile.push({ file, text, hits })
      allHits.push(...hits)
    }
  }
  const toRel = (file) => relative(root, file).replaceAll('\\', '/')
  // 排除面统计（task-282）：「×N 文件 / M 条命中未计入」必须每次都能算出来并打印，不许静默
  const excludedStats = {
    scopes: scan.excluded.map((ex) => ({ glob: ex.glob, reason: ex.reason, files: ex.files.length, hits: ex.files.reduce((n, f) => n + checkMarkdown(readFileSync(f, 'utf8'), f).length, 0) })),
  }
  excludedStats.files = excludedStats.scopes.reduce((n, s) => n + s.files, 0)
  excludedStats.hits = excludedStats.scopes.reduce((n, s) => n + s.hits, 0)
  const { baselineHits, newHits, stale, driftHits } = partitionHits(allHits, entries, toRel)
  const baselineSet = new Set(baselineHits)
  // --update-baseline：只打印预览，--yes 才写（合并前审新增/减少）
  if (opts.updateBaseline) {
    const plan = planBaseline(entries, allHits, toRel)
    if (!opts.yes) {
      process.stdout.write(
        `[check-md-emphasis] --update-baseline 待确认（未写入）：${plan.next.length} 条（新增 ${plan.added} / 减少 ${plan.removed}）\n` +
          `基线文件：${displayPath}\n确认请加 --yes\n`,
      )
      return 2
    }
    const { total, added, removed } = writeBaseline(baselinePath, allHits, toRel, entries)
    process.stdout.write(`[check-md-emphasis] 基线已更新：${displayPath} 共 ${total} 条（新增 ${added} / 减少 ${removed}）\n`)
    return 0
  }
  if (opts.json) {
    process.stdout.write(
      `${JSON.stringify(
        {
          files: files.length,
          hits: allHits.length,
          baselineHits: baselineHits.length,
          newHits: newHits.length,
          staleBaseline: stale.length,
    driftBaseline: (driftHits ?? []).length,
    driftDetail: (driftHits ?? []).map((h) => ({ file: toRel(h.file), line: h.line, col: h.col, char: h.char, fp: h.fp })),
        suspectItalic: suspectItalicOfFiles(byFile, newHits, toRel).length,
        suspectItalicDetail: suspectItalicOfFiles(byFile, newHits, toRel),
          baselineFile: displayPath,
          excluded: excludedStats,
          results: byFile.map((f) => ({
            file: toRel(f.file),
            hits: f.hits.map((h) => ({
              line: h.line,
              col: h.col,
              char: h.char,
              reason: h.reason,
              baseline: baselineSet.has(h),
            })),
          })),
        },
        null,
        2,
      )}\n`,
    )
    return newHits.length === 0 ? 0 : 1
  }
  for (const f of byFile) {
    for (const h of f.hits) {
      const snippet = f.text.split(/\r?\n/u)[h.line - 1]?.trim().slice(0, 120) ?? ''
      const mark = baselineSet.has(h) ? '[存量] ' : '[新增] '
      process.stdout.write(`${mark}${formatHit(h, root)}  ${snippet}\n`)
    }
  }
  process.stdout.write(
    `\n[check-md-emphasis] ${files.length} 文件 / ${allHits.length} 命中（新增 ${newHits.length} / 存量 ${baselineHits.length}）` +
      `；基线 ${entries.length} 条，未命中存量 ${stale.length} 条` +
      ((driftHits ?? []).length ? `；drift ${(driftHits ?? []).length} 处（位置移动但内容一致 ⇒ 不计 exit，仅提示）` : '') +
      `\n[check-md-emphasis] 排除面: ${excludedStats.scopes.length === 0 ? '无' : excludedStats.scopes.map((s) => `${s.glob} ×${s.files} 文件（${s.hits} 条命中未计入）`).join('；')}` +
      '\n',
  )
  // --fix：用全部命中（含存量）——存量清理时批量「落单 * / _ 包进反引号」
  if (opts.fix && allHits.length > 0) {
    const fixes = []
    for (const f of byFile) {
      const singleHits = f.hits.filter((h) => h.char.length === 1)
      if (singleHits.length === 0) continue
      const { text: next, changed } = applyFixes(f.text, singleHits)
      if (changed > 0) fixes.push({ file: f.file, next, changed })
    }
    if (!opts.yes) {
      process.stdout.write('[check-md-emphasis] --fix 待确认（未写入）；将把以下落单符号包进反引号：\n')
      for (const f of fixes) {
        process.stdout.write(`  ${relative(root, f.file).replaceAll('\\', '/')}  ${f.changed} 处\n`)
      }
      process.stdout.write('确认请加 --yes\n')
      return 2
    }
    for (const f of fixes) writeFileSync(f.file, f.next, 'utf8')
    process.stdout.write(
      `[check-md-emphasis] 已修复 ${fixes.length} 文件 / ${fixes.reduce((n, f) => n + f.changed, 0)} 处\n`,
    )
    return fixes.length > 0 ? 0 : 1
  }
  return newHits.length === 0 ? 0 : 1
}

const invokedDirectly = (() => {
  try {
    return Boolean(process.argv[1]) && import.meta.url === pathToFileURL(resolve(process.argv[1])).href
  } catch {
    return false
  }
})()
if (invokedDirectly) process.exit(process.argv.includes('--selftest') ? runSelftest() : main(process.argv.slice(2)))
