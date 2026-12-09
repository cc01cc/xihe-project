#!/usr/bin/env node
/**
 * 写后失效普查门（task-937 / R74）。
 *
 * <p><b>为什么存在</b>：用户点名的缺陷是「很多组件要整页刷新后才更新值」。本项目**不是**
 * 没有状态管理（Pinia 已在用），缺的是写动作成功后的**读面失效**：创建/改名/绑定/发送
 * 之后只在 mount 或列表为空时读过一次，派生字段（标题/成员）就永远停在旧值。本门把
 * 「写调用之后，同一函数内是否出现读面刷新」变成可枚举、可基线的读数，防止新调用点
 * 继续走同一条短路。</p>
 *
 * <p><b>判据（一条）</b>：扫描 `src/**`（排除 `__tests__`）里的 `api.<写动词>*` 与 `apiPost`，
 * 在**同一函数**内、该调用之后必须出现刷新记号：`load*` / `refresh*` / `reload*` /
 * `invalidate*` / `applySessionRecord` / `replaceFromServer` / `upsertSession` / `readRevision`。
 * 没有 ⇒ 记一条 finding。存量收进 `scripts/write-invalidate-baseline.json`，**只减不增**。</p>
 *
 * <p><b>方法名来源</b>：`HTTP_METHODS` 从 `src/composables/api/*.ts` 分片派生（task-1072；
 * task-1032 拆分后 `api.ts` 只剩 re-export barrel）。提取为空 ⇒ `E_HTTP_METHODS_EMPTY` + exit 2，
 * 禁止静默退化成「只看动词」，否则门失明与门通过无法在读数上区分。</p>
 *
 * <p><b>已知盲区（诚实登记）</b>：① 不建 AST，「同一函数」用括号配对近似，跨函数把刷新写在
 * 调用方不算命中（那正是本门要咬的形态）；② 只认 `api.*` 与 `apiPost`，别的 HTTP 封装不在
 * 判据内；③ 刷新记号是词法判据，不验证它真的打到了对应读面。</p>
 *
 * <p><b>函数归属（task-1073）</b>：`FUNCTION_START` 认三类形态 —— 具名 `function`、
 * `const name = (…) => {`、以及**对象/类方法简写** `name(…): T {`（Pinia
 * `defineStore({ actions: { … } })` 与 task-1032 拆分后的 `sessionRun.ts` 都落在第三类）。
 * 方法简写分支必须过 `CONTROL_KEYWORDS` 黑名单：裸 `name(...)` 形态与 `if (`/`for (`/
 * `switch (` 无法区分，误当 owner 会把归属改名成关键字、制造假 FAIL（Lead 实测 21→36 findings）。
 * 确实取不到 owner 时**不再退回全文宽松判据**，而是记一条 `top-level` finding 并在汇总行
 * 打印 `top_level_n=`，让「判据被放松」这件事在读数上可见。</p>
 *
 * 用法：
 *   node scripts/check-write-invalidate.mjs [--json] [--write-baseline] [--selftest] [路径…]
 * 退出码：0 通过（findings ≤ baseline）/ 1 新增或超基线 / 2 用法或环境错误 / selftest 不符 1。
 */
import {
    mkdirSync,
    mkdtempSync,
    readdirSync,
    readFileSync,
    rmSync,
    statSync,
    writeFileSync,
} from "node:fs";
import { join, relative, resolve } from "node:path";
import { tmpdir } from "node:os";
import {
    diff,
    extractExtras,
    loadBaseline,
    writeBaseline,
} from "../../devkit-core/src/ratchet/index.mts";

const ROOT = resolve(import.meta.dirname, "..");
const BASELINE = join(ROOT, "scripts", "write-invalidate-baseline.json");
const SKIP = new Set(["node_modules", "dist", ".tmp", "test-results", "e2e-results", ".git"]);
const EXT = /\.(ts|tsx|mts|cts|vue)$/;
const WRITE_CALL = /\bapi\.([A-Za-z0-9_$]+)\s*\(|\bapiPost\s*\(/g;
const WRITE_VERB =
    /^(create|update|delete|rename|archive|bind|unbind|attach|detach|add|remove|set|put|post|patch|submit|save|publish|revoke|grant|fork|start|stop|cancel|approve|reject|invite|upload|move|copy)/;
const REFRESH =
    /\b(load[A-Za-z0-9_]*|refresh[A-Za-z0-9_]*|reload[A-Za-z0-9_]*|invalidate[A-Za-z0-9_]*|applySessionRecord|replaceFromServer|upsertSession|readRevision)\b/;

/**
 * 委托刷新（task-1073 第三条路）。**不扩裸词表**：只有能给出「定义点证据」的委托才算刷新，
 * 且定义体每次扫描都重新验证 ⇒ 把 helper 内部的刷新删掉，门会自动变红，白名单不会烂成
 * 第二个假绿。两类：
 *
 * ① **同文件本地 helper**（`localDelegate`）：调用名在同一文件内**存在同名函数定义**，
 *    且定义体满足 `delegateQualifies`（见该函数的三条判据）。
 * ② **跨模块 store 方法**（`CROSS_MODULE_DELEGATES`）：白名单逐条登记，每条必须写
 *    定义点 `file:line` + 内部刷新行号；扫描时按同一判据**重新验证定义体**，验不过即不认。
 * ③ **逐字段投影 helper**（`projectionDelegate`，task-1073 裁定 b-3）：调用点把本次
 *    `await api.*` 的返回值变量直接传给 helper，且 helper 体内有 ≥2 行 `A.field = B.field`
 *    的同名字段投影。它是「写响应 → 视图态」的整对象投影，等价于把响应写进读面。
 *    只认「实参就是本次写调用的返回值」，不接受任意局部对象——否则随便一个投影函数
 *    都能替所有写调用背书，白名单会退化成第二个假绿。
 */
// 判据 (b-1)：对 .value 指向的响应式集合做就地变更。
const REFRESH_MUTATION =
    /[A-Za-z0-9_$.]*\.value\.(?:push|pop|shift|unshift|splice|sort|reverse)\s*\(/;
// 判据 (b-1b)：把 .value 指向的集合**整体替换**成同一集合的派生结果。
// 与「写错误态」的界线在两侧：必须是同一个 `.value` 集合替换为自身的
// filter/concat/slice/map 结果（`myMemories.value = myMemories.value.filter(...)`）。
// `state.error = message` 这类只改单个字段的赋值不匹配，因此不会被误认成刷新。
// 不可变更新在 Vue/Pinia 里同样触发响应式失效，故与 push/splice 等价。
const REFRESH_REPLACE =
    /[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*\.value\s*=\s*[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*\.value\.(?:filter|concat|slice|map)\s*\(/;
// 判据 (b-1c)：同一 ref 的**不可变合并**。展开自身后再写回，等于用新对象替换读面；
// 反向引用 `\1` 保证两侧是同一个 ref（`state.error = message` 这类不匹配）。
// 加 400 字符上界，避免跨函数把后面的无关更新当成这次写的失效。
const REFRESH_IMMUTABLE_MERGE =
    /([A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*)\.value\s*=\s*\{\s*\.\.\.\s*\1\.value\b[\s\S]{0,400}?\}/;
// 判据 (b-1d)：不可变合并的同时对子集合做 filter/slice/map 派生（移除/裁剪行）。
const REFRESH_IMMUTABLE_NESTED = new RegExp(
    String.raw`([A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*)\.value\s*=\s*\{\s*\.\.\.\s*\1\.value\b` +
        String.raw`[\s\S]{0,400}?\b\1\.value\.(?:[A-Za-z0-9_$]+\.)*` +
        String.raw`(?:filter|concat|slice|map)\s*\(`,
);
// 判据 (b-2)：把 `await api.*` 的响应**整体**写进 ref。
// 只认「响应变量 ⇒ .value 赋值」这一条链路，禁止泛化成「任何 .value 赋值都算刷新」——
// 否则 `problem.value = toOrgWriteProblem(cause)` 这类**写错误态**也会被认成刷新（实测 run() 就会中招）。
const RESPONSE_BINDING = /(?:const|let)\s+([A-Za-z0-9_$]+)\s*=\s*await\s+api\./g;
// 判据 (b-3) 的体部分：`A.field = B.field`（两侧同名字段）的逐字段投影，按字段名去重计数。
// 只认同名字段，避免 `state.error = message` 这类「写错误态」被算成投影。
const FIELD_PROJECTION =
    /^\s*([A-Za-z0-9_$.]+)\.([A-Za-z0-9_$]+)\s*=\s*([A-Za-z0-9_$.]+)\.\2\s*;?\s*$/gm;
const MIN_FIELD_PROJECTIONS = 2;

function fieldProjectionCount(body) {
    const fields = new Set();
    for (const match of body.matchAll(FIELD_PROJECTION)) fields.add(match[2]);
    return fields.size;
}
/**
 * 跨模块委托白名单。每条 = 定义点 + 内部刷新点，缺任一或定义体验证不通过 ⇒ 不认（并在
 * 全树扫描时报 `E_DELEGATE_UNVERIFIED`，见 `verifyCrossModuleDelegates`）。
 */
const CROSS_MODULE_DELEGATES = [
    {
        name: "addWorkspacelessSession",
        file: "src/stores/session.ts",
        line: 240,
        // 定义体内部刷新：:247 `invalidateReadViews()`（命中判据 a 的 `invalidate*`）。
        refreshAt: "src/stores/session.ts:247 invalidateReadViews()",
    },
];

/**
 * 事件委托白名单（task-937 收口期新增）。组件自己不刷新，而是 `emit(<event>)` 把
 * 生命周期交给宿主；宿主的 `@<event>` 绑定一个真正读面刷新的 handler。
 *
 * 这条链路**不能靠猜**：门的词法扫描看不到 `.vue` 模板绑定，只能靠登记后逐条复核。
 * 每条必须给出五件事，缺一件或验不过 ⇒ `E_EMIT_DELEGATE_UNVERIFIED` + exit 2，
 * 与 `CROSS_MODULE_DELEGATES` 同样的「白名单不许烂成第二个假绿」原则：
 *   - `file`        : 发事件的组件（相对 `packages/ui`）
 *   - `functionName`: 发事件的那个函数（写调用在同一函数内，才允许放行）
 *   - `event`       : 事件名（`emit("x")` 与 `@x` 必须同名）
 *   - `consumerFile`: 宿组件（相对 `packages/ui`）
 *   - `refreshCall`: 宿主绑定的 handler 名；其定义体必须命中 `REFRESH_CALL`
 * 另有 `templateAnchor`：宿主体内 `<… @event="…">` 的原文片段，用于证明绑定行没被删。
 */
const EMIT_DELEGATES = [
    {
        file: "src/components/settings/AgentTemplateDetailDrawer.vue",
        functionName: "submitCreate",
        event: "created",
        consumerFile: "src/components/settings/AgentTemplatesPanel.vue",
        refreshCall: "loadList",
    },
    {
        file: "src/features/org-members/components/OrgMemberInstanceAgentSection.vue",
        functionName: "confirmAction",
        event: "changed",
        consumerFile: "src/features/org-members/components/OrgMemberDetailSheet.vue",
        refreshCall: "forwardChanged",
    },
    {
        // 两跳链路：sheet 只做转发，真正的刷新在列表页的 `load`。
        // 两条都必须登记，缺任一条 verify 会报 E_EMIT_DELEGATE_UNVERIFIED。
        file: "src/features/org-members/components/OrgMemberDetailSheet.vue",
        functionName: "forwardChanged",
        event: "changed",
        consumerFile: "src/features/org-members/components/OrgUnitMemberList.vue",
        refreshCall: "load",
    },
    {
        file: "src/features/workspace/components/MemberPermissionDefaultsDialog.vue",
        functionName: "save",
        event: "saved",
        consumerFile: "src/features/workspace/pages/WorkspaceMembersView.vue",
        refreshCall: "loadMembers",
    },
    {
        file: "src/features/workspace/components/SessionMemberDetailDrawer.vue",
        functionName: "save",
        event: "changed",
        consumerFile: "src/features/workspace/components/SessionParticipantsPanel.vue",
        refreshCall: "reloadAfterDetailChange",
    },
    {
        file: "src/features/workspace/components/SessionMemberDetailDrawer.vue",
        functionName: "resetToWorkspaceDefault",
        event: "changed",
        consumerFile: "src/features/workspace/components/SessionParticipantsPanel.vue",
        refreshCall: "reloadAfterDetailChange",
    },
    {
        file: "src/features/workspace/components/WorkspaceMembersPanel.vue",
        functionName: "handleAdd",
        event: "added",
        consumerFile: "src/features/workspace/pages/WorkspaceMembersView.vue",
        refreshCall: "onMemberAdded",
    },
];

/** 定义体是否构成「读面刷新」；三条判据全部可机械复核，不接受裸名字。 */
function delegateQualifies(body) {
    // (a) 体内**调用**了刷新函数。必须带 `(`，否则 `state.loaded = true` 里的 `loaded`
    //     会被 REFRESH 的 `load[A-Za-z0-9_]*` 误命中（task-1073 实测：sessionTier.ts:85）。
    if (REFRESH_CALL.test(body)) return true;
    // (b-1) 响应式集合就地更新。
    if (REFRESH_MUTATION.test(body)) return true;
    // (b-1b) 响应式集合整体替换为自身派生结果（filter/concat/slice/map）。
    if (REFRESH_REPLACE.test(body)) return true;
    // (b-1c)/(b-1d) 同一 ref 的不可变合并（含合并时对子集合做派生）。
    if (REFRESH_IMMUTABLE_MERGE.test(body)) return true;
    if (REFRESH_IMMUTABLE_NESTED.test(body)) return true;
    // (d) 服务端重读 + 吸收进响应式读面。
    if (SERVER_READ.test(body) && ABSORBS_RESULT.test(body)) return true;
    // (b-2) `await api.*` 的响应整体赋给 ref。
    const bound = [...body.matchAll(RESPONSE_BINDING)].map((match) => match[1]);
    if (bound.length === 0) return false;
    const assign = new RegExp(
        String.raw`[A-Za-z0-9_$.]*\.value\s*=\s*(?:` + bound.join("|") + String.raw`)\b`,
    );
    return assign.test(body);
}

// 刷新「调用」形态（委托判据专用，比 REFRESH 更严：必须是在被调用）。
const REFRESH_CALL =
    /\b(?:load|refresh|reload|invalidate)[A-Za-z0-9_]*\s*\(|\b(?:applySessionRecord|replaceFromServer|upsertSession|readRevision)\s*\(|\bon(?:Reload|Refresh|Invalidate)[A-Za-z0-9_]*\s*\(/;

// 判据 (d)：服务端重读并吸收。`probeOne` 这类 helper 名字里没有 load/refresh，
// 但体内确实 `await api.get*/list*` 取回新状态，再 absorb*/set*/apply* 写进读面。
// 必须同时满足「读」与「吸收」两条；只读不写或只写不读都不算刷新，避免放松成裸词。
const SERVER_READ = /\bawait\s+api\.(?:get|list)[A-Za-z0-9_$]*\s*\(/;
const ABSORBS_RESULT =
    /\.value\s*=|\b(?:absorb|apply|set|replace|upsert|merge|write)[A-Za-z0-9_$]*\s*\(/;

/**
 * 本文件内的委托定义。用 `functionSpans` 取体，避免把调用当定义。
 * - `qualified`：定义体直接满足 (a)/(b-1)/(b-2) ⇒ 按名字算委托；
 * - `projection`：定义体有 ≥2 个同名字段投影 ⇒ **候选**，还必须在调用点满足 (b-3)
 *   「实参来自本次 `await api.*` 的结果变量」才算委托。
 */
function delegateDetails(text) {
    const qualified = new Map();
    const projection = new Map();
    for (const span of functionSpans(text)) {
        const body = text.slice(span.start, span.end + 1);
        if (!qualified.has(span.name) && delegateQualifies(body)) qualified.set(span.name, body);
        const count = fieldProjectionCount(body);
        if (count >= MIN_FIELD_PROJECTIONS && count > (projection.get(span.name) ?? 0)) {
            projection.set(span.name, count);
        }
    }
    return { qualified, projection };
}

/** 跨模块白名单的定义点是否仍然成立（定义存在 + 定义体合格 + 刷新行仍在其内）。 */
function verifyCrossModuleDelegates(dirFiles) {
    const problems = [];
    for (const entry of CROSS_MODULE_DELEGATES) {
        // 定义点证据与「本次扫了哪些根」无关：按子路径扫描时定义文件可能不在扫描集内，
        // 此时直接按 ROOT 读定义文件，否则 `node … <子目录>` 会误报 E_DELEGATE_UNVERIFIED。
        let raw = dirFiles.get(entry.file);
        if (raw === undefined) {
            try {
                raw = readFileSync(join(ROOT, entry.file), "utf8");
            } catch {
                raw = undefined;
            }
        }
        if (raw === undefined) {
            problems.push(`${entry.name}: 定义文件缺失 ${entry.file}`);
            continue;
        }
        const text = stripComments(raw);
        const span = functionSpans(text).find((s) => s.name === entry.name);
        if (!span) {
            problems.push(`${entry.name}: ${entry.file} 内找不到同名函数定义 ⇒ 白名单条目已失效`);
            continue;
        }
        const body = text.slice(span.start, span.end + 1);
        if (!delegateQualifies(body)) {
            problems.push(
                `${entry.name}: ${entry.file} 的定义体不再满足委托判据 ⇒ 内部刷新已被删掉`,
            );
            continue;
        }
        // 定义点行号必须对得上：卡面要求「定义点 file:line + 内部刷新行号」是硬证据，
        // 不能让行号随便漂（漂了就说明文件被动过、白名单需要重审）。
        const defLine = text.slice(0, span.start).split("\n").length;
        if (entry.line && Math.abs(defLine - entry.line) > 2) {
            problems.push(
                `${entry.name}: 定义点行号漂移（登记 ${entry.file}:${entry.line}，实测 :${defLine}）`,
            );
        }
        const proof = /^(.+):(\d+)\s+(.+)$/.exec(entry.refreshAt ?? "");
        if (proof) {
            const at = raw.split("\n")[Number(proof[2]) - 1] ?? "";
            if (!at.includes(proof[3].trim())) {
                problems.push(`${entry.name}: 登记的内部刷新点 ${entry.refreshAt} 在该行已不存在`);
            }
        }
    }
    return problems;
}

/**
 * 事件委托白名单是否仍然成立。四处证据一个都不能少，否则这条「emit 后由宿主刷新」
 * 就会退化成无人复核的口号：
 *   ① 发事件组件里存在 `function <functionName>`，且其体内确实出现 `emit("<event>")`；
 *   ② 宿组件模板里存在 `@<event>="<refreshCall>"`（允许 `@event="handler"` 或
 *      `@event="handler(...)"` 两种写法，后者取 handler 名再验定义体）；
 *   ③ 宿组件里存在 `<refreshCall>` 的函数定义，且体内命中 `REFRESH_CALL`；
 *   ④ 若登记了 `refreshAt`（`file:line 片段`），该行必须仍包含那段代码。
 * 任一不过 ⇒ 报问题，main() 以 `E_EMIT_DELEGATE_UNVERIFIED` 退出 2。
 */
function verifyEmitDelegates(dirFiles) {
    const problems = [];
    const read = (file) => {
        let raw = dirFiles.get(file);
        if (raw === undefined) {
            try {
                raw = readFileSync(join(ROOT, file), "utf8");
            } catch {
                raw = undefined;
            }
        }
        return raw;
    };
    for (const entry of EMIT_DELEGATES) {
        const tag = `${entry.file}|${entry.functionName}|@${entry.event}`;
        const emitterRaw = read(entry.file);
        if (emitterRaw === undefined) {
            problems.push(`${tag}: 发事件文件缺失 ${entry.file}`);
            continue;
        }
        const emitter = stripComments(emitterRaw);
        const spans = functionSpans(emitter).filter((span) => span.name === entry.functionName);
        if (spans.length === 0) {
            problems.push(`${tag}: ${entry.file} 内找不到函数 ${entry.functionName}`);
            continue;
        }
        const emitRe = new RegExp(
            String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
        );
        const emitting = spans.some((span) => emitRe.test(emitter.slice(span.start, span.end + 1)));
        if (!emitting) {
            problems.push(`${tag}: 函数 ${entry.functionName} 体内已不再 emit("${entry.event}")`);
            continue;
        }
        const consumerRaw = read(entry.consumerFile);
        if (consumerRaw === undefined) {
            problems.push(`${tag}: 宿主文件缺失 ${entry.consumerFile}`);
            continue;
        }
        // 模板里的 `@event="..."` 必须能在**原文**里找到（stripComments 会抹掉 HTML 注释，
        // 但模板不是 JS 注释，直接读原文更贴近真实绑定）。
        const bindingRe = new RegExp(
            String.raw`@` + escapeName(entry.event) + String.raw`\s*=\s*"([^"]+)"`,
        );
        const binding = bindingRe.exec(consumerRaw);
        if (!binding) {
            problems.push(
                `${tag}: 宿主 ${entry.consumerFile} 未绑定 @${entry.event} ⇒ emit 后无人刷新`,
            );
            continue;
        }
        const handlerExpr = binding[1].trim();
        const handlerName =
            /^([A-Za-z0-9_$]+)\s*$/u.exec(handlerExpr)?.[1] ??
            /^([A-Za-z0-9_$]+)\s*\(/u.exec(handlerExpr)?.[1];
        if (!handlerName) {
            problems.push(
                `${tag}: @${entry.event} 的绑定不是可复核的 handler 名（实测 "${handlerExpr}"）`,
            );
            continue;
        }
        if (entry.refreshCall && handlerName !== entry.refreshCall) {
            problems.push(
                `${tag}: @${entry.event} 现绑定 ${handlerName}，登记的是 ${entry.refreshCall} ⇒ 需重审`,
            );
            continue;
        }
        const consumer = stripComments(consumerRaw);
        const handlerSpan = functionSpans(consumer).find((span) => span.name === handlerName);
        if (!handlerSpan) {
            problems.push(`${tag}: 宿主内找不到 handler ${handlerName} 的定义`);
            continue;
        }
        const handlerBody = consumer.slice(handlerSpan.start, handlerSpan.end + 1);
        // 转发型节点：handler 自己不刷新，而是把同一事件继续 emit 给下一跳；
        // 下一跳必须也有登记（否则整条链路在某处断了）。这比「看 handler 名字里带 load」
        // 更严格：名字可以随便起，emit 语句与下一条登记必须同时存在。
        const forwardRe = new RegExp(
            String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
        );
        const forwards = forwardRe.test(handlerBody);
        const hasNextHop =
            forwards &&
            EMIT_DELEGATES.some(
                (next) =>
                    next.file === entry.consumerFile &&
                    next.functionName === handlerName &&
                    next.event === entry.event,
            );
        if (!REFRESH_CALL.test(handlerBody) && !hasNextHop) {
            problems.push(
                `${tag}: handler ${handlerName} 既不刷新也不把 @${entry.event} 转发给下一跳`,
            );
            continue;
        }
        if (entry.refreshAt) {
            const proof = /^(.+):(\d+)\s+(.+)$/.exec(entry.refreshAt);
            if (proof) {
                const at = (read(proof[1]) ?? "").split("\n")[Number(proof[2]) - 1] ?? "";
                if (!at.includes(proof[3].trim())) {
                    problems.push(`${tag}: 登记的刷新点 ${entry.refreshAt} 在该行已不存在`);
                }
            }
        }
    }
    return problems;
}
/**
 * 方法简写分支的黑名单：这些名字后面跟 `(` 只可能是控制流/表达式，不是函数定义。
 * 命中黑名单的匹配整条丢弃（不建立 span），否则 `if`/`for` 会冒充 owner 名。
 */
const CONTROL_KEYWORDS = new Set([
    "if",
    "for",
    "while",
    "switch",
    "catch",
    "do",
    "else",
    "try",
    "finally",
    "return",
    "typeof",
    "function",
    "new",
    "await",
    "yield",
    "with",
    "delete",
    "void",
    "instanceof",
    "in",
    "of",
    "case",
    "default",
    "throw",
]);

// 第三分支（方法简写）允许 `async` 前缀与 TS 返回类型注解 `: Promise<X>`；
// 返回类型段禁止 `;` 与 `=`，避免把 `foo(a); x = {` 这类跨语句误配成函数体。
// 签名段一律用「一层嵌套」`(?:[^()]|\([^()]*\))*`：`[^)]*` 遇到参数默认值里的
// `t("…")` 会在内层 `)` 提前收尾，实测让 `session.ts` 的 `createSession` 归不了属。
const FUNCTION_START =
    /(?:async\s+)?function\s+([A-Za-z0-9_$]+)\s*(?:<[^<>]*>)?\((?:[^()]|\([^()]*\))*\)\s*(?::[^{;=]*)?\{|(?:const|let|var)\s+([A-Za-z0-9_$]+)\s*=\s*(?:async\s*)?\([^;]*?\)\s*=>\s*\{|(?:async\s+|static\s+|get\s+|set\s+)*([A-Za-z0-9_$]+)\s*(?:<[^<>]*>)?\((?:[^()]|\([^()]*\))*\)\s*(?::[^{;=]*)?\{/g;

function stripComments(text) {
    return text.replace(
        /("(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\.)*`)|(\/\/[^\n]*|\/\*[\s\S]*?\*\/)/g,
        (m, str, comment) => str || comment.replace(/[^\n]/g, " "),
    );
}

function collectFiles(roots) {
    const files = [];
    /**
     * 本门扫的是**调用方**；`api.ts` 与拆分后的 `api/` 分片是 HTTP 客户端定义处，
     * 不是写后读面（task-1072：只排 `api.ts` 会把定义处自己的 `apiPost` 当调用方扫）。
     */
    function isApiDefinition(display) {
        return display === "src/composables/api.ts" || display.startsWith("src/composables/api/");
    }
    function walk(dir) {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
            if (SKIP.has(entry.name) || entry.name === "__tests__") continue;
            const path = join(dir, entry.name);
            if (entry.isDirectory()) walk(path);
            else if (EXT.test(entry.name)) {
                const display = relative(ROOT, path).replace(/\\/g, "/");
                if (!isApiDefinition(display)) files.push(path);
            }
        }
    }
    for (const root of roots) {
        const path = resolve(ROOT, root);
        let stats;
        try {
            stats = statSync(path);
        } catch {
            console.error("FAIL 路径不存在: " + root);
            process.exit(2);
        }
        if (stats.isDirectory()) walk(path);
        else files.push(path);
    }
    return files;
}

/** 括号配对；返回与 `openIndex` 处的 `{` 配对的 `}` 下标，找不到就退回到文本末尾。 */
function matchBrace(text, openIndex) {
    let depth = 0;
    for (let i = openIndex; i < text.length; i += 1) {
        if (text[i] === "{") depth += 1;
        else if (text[i] === "}") {
            depth -= 1;
            if (depth === 0) return i;
        }
    }
    return text.length - 1;
}

function functionSpans(text) {
    const spans = [];
    for (const match of text.matchAll(FUNCTION_START)) {
        const name = match[1] ?? match[2] ?? match[3] ?? "anonymous";
        // 方法简写分支认到的名字落在黑名单 ⇒ 那不是函数定义，丢弃整条匹配。
        if (CONTROL_KEYWORDS.has(name)) continue;
        const openIndex = match.index + match[0].lastIndexOf("{");
        spans.push({ name, start: match.index, end: matchBrace(text, openIndex) });
    }
    return spans;
}

/**
 * `src/composables/api/*.ts` 分片里真实存在的 HTTP 方法名。只认这些名字，避免把
 * Dockview 之类同名实例（`api.addPanel` / `api.setActive`）误当成写调用。
 * `apiPost` 是单独的 HTTP helper，另算。
 */
const METHOD_EXTRACT = /^\s{4}(?:async\s+)?([A-Za-z0-9_$]+)\s*\(/gm;

function collectHttpMethodNames(dir = join(ROOT, "src", "composables", "api")) {
    const names = new Set();
    let files = 0;
    let entries;
    try {
        entries = readdirSync(dir, { withFileTypes: true });
    } catch {
        return { names, files };
    }
    for (const entry of entries) {
        if (!entry.isFile() || !entry.name.endsWith(".ts")) continue;
        files += 1;
        const source = readFileSync(join(dir, entry.name), "utf8");
        for (const match of source.matchAll(METHOD_EXTRACT)) names.add(match[1]);
    }
    return { names, files };
}

const API_METHODS = collectHttpMethodNames();
const HTTP_METHODS = API_METHODS.names;

/** 空集合 = 门失明（提取式失效或分片被挪走）；必须与「门通过」在读数上可区分。 */
function httpMethodsError(names) {
    if (names.size > 0) return null;
    return (
        "E_HTTP_METHODS_EMPTY: 未能从 src/composables/api/*.ts 提取任何 HTTP 方法名；" +
        "门无法区分 api.* 写调用与同名实例，拒绝退化为「只看动词」"
    );
}

/**
 * 扫描一个文件。`options.delegateNames` = 本文件内**已通过定义体严格验证**的本地委托名
 * （见 `localDelegates`）；跨模块委托由 `main()` 先验证白名单再并入。
 * 每个被委托放过的位置都记进 `DELEGATE_USES`，供证据逐条回溯（谁放了行、依据哪个定义）。
 */
function scanText(displayPath, rawText, options = {}) {
    const text = stripComments(rawText);
    const spans = functionSpans(text);
    const findings = [];
    const details = delegateDetails(text);
    const delegates = options.delegateNames ?? new Set(details.qualified.keys());
    const projectionDelegates = options.projectionDelegates ?? details.projection;
    for (const match of text.matchAll(WRITE_CALL)) {
        const index = match.index;
        const method = match[1];
        if (method && !options.allowAnyName) {
            if (!WRITE_VERB.test(method) || !HTTP_METHODS.has(method)) continue;
        }
        // 取完整方法名（不含参数）作为 key。
        const call = method ? "api." + method : "apiPost";
        const owner =
            spans
                .filter((span) => span.start <= index && index <= span.end)
                .sort((a, b) => b.start - a.start)[0] ?? null;
        const line = text.slice(0, index).split("\n").length;
        if (!owner) {
            // 顶层作用域**无法证明**「同一函数内有读面刷新」。旧实现把判据悄悄换成
            // 「本行之后全文」，于是文件任意角落的一个 `load*` 就能替所有裸调用背书
            // （task-1073 实测：31/85 写调用走这条路，全部因文件后面某处有刷新而通过）。
            // 现在按要求 3(a) 记一条 `top-level` finding，让它进基线/点名，而不是静默放行。
            findings.push({ file: displayPath, function: "top-level", call, line });
            continue;
        }
        // 同一函数内出现刷新记号即放行；`REFRESH_REPLACE` 单独判一次，因为它是
        // 「集合整体替换」而不是裸词（`REFRESH` 的 `load*` 词表会误命中 `loaded`）。
        const after = text.slice(index, owner.end);
        if (
            REFRESH.test(after) ||
            REFRESH_REPLACE.test(after) ||
            REFRESH_IMMUTABLE_MERGE.test(after) ||
            REFRESH_IMMUTABLE_NESTED.test(after) ||
            (SERVER_READ.test(after) && ABSORBS_RESULT.test(after))
        ) {
            continue;
        }
        // 委托刷新：同一函数内调用了「有定义点证据」的 helper ⇒ 视同已做读面失效。
        // 判据在定义体上，不在这行上；所以删掉 helper 内部刷新后这里会自动失效。
        const segment = text.slice(index, owner.end);
        const used = [...delegates].filter((name) => {
            const re = new RegExp(String.raw`\b` + escapeName(name) + String.raw`\s*\(`);
            return re.test(segment);
        });
        if (used.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: used,
            });
            continue;
        }
        // (b-3) 逐字段投影：helper 体 ≥2 个同名字段投影，且实参就是本次写调用的返回值变量。
        const projected = [...projectionDelegates.keys()].filter(
            (name) =>
                !delegates.has(name) && projectionDelegateUsed({ text, segment, index, name }),
        );
        if (projected.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: projected,
            });
            continue;
        }
        // 事件委托：组件不自己刷新，而是 emit 给宿主；宿主绑定 handler 同步刷新读面。
        // 只在「同文件 + 同函数 + 当前写调用之后确实 emit」三个条件同时成立时放行，
        // 且白名单条目已在 main() 里逐条通过 verifyEmitDelegates 复核。
        const emitUsed = (options.emitDelegates ?? []).filter((entry) => {
            if (entry.file !== displayPath || entry.functionName !== owner.name) return false;
            const re = new RegExp(
                String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
            );
            return re.test(segment);
        });
        if (emitUsed.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: emitUsed.map((entry) => `emit:${entry.event}`),
            });
            continue;
        }
        findings.push({ file: displayPath, function: owner.name, call, line });
    }
    return findings;
}

// 每次 main()/runProbe() 全量扫描前重置；单文件 selftest 也会用到，故用惰性初始化。
globalThis.DELEGATE_USES ??= [];

/** 委托名要进正则，先转义（`$` 在标识符里合法）。 */
function escapeName(name) {
    return name.replace(/[$.*+?^{}()|[\]\\]/g, String.raw`\$&`);
}

/**
 * 判据 (b-3) 的调用点部分：helper 的实参必须由**本次**写调用的返回值变量传入。
 * 只认 `const|let|var <var> = await ` 这一种直接前缀（多行实参也成立），且 helper 的
 * 实参列表里出现同一个 `<var>`。这样「随便拿一个局部对象逐字段投影」不会被当成刷新。
 */
function projectionDelegateUsed({ text, segment, index, name }) {
    const prefix = text.slice(0, index).split("\n").pop() ?? "";
    const binding = /^\s*(?:const|let|var)\s+([A-Za-z0-9_$]+)\s*=\s*await\s*$/.exec(prefix);
    if (!binding) return false;
    const variable = binding[1];
    const call = new RegExp(String.raw`\b` + escapeName(name) + String.raw`\s*\(([^()]*)\)`).exec(
        segment,
    );
    if (!call) return false;
    return new RegExp(String.raw`\b` + escapeName(variable) + String.raw`\b`).test(call[1]);
}

function keyOf(finding) {
    return `${finding.file}|${finding.function}|${finding.call}`;
}

function group(findings) {
    const entries = {};
    for (const finding of findings) {
        const key = keyOf(finding);
        entries[key] = (entries[key] ?? 0) + 1;
    }
    return entries;
}

/**
 * Baseline I/O is the ratchet engine (task-1145); the judgement below is not.
 *
 * `readBaseline` keeps the shipped tolerance: a missing or unreadable file is an
 * empty baseline, which makes every finding read as new (red), never as green.
 */
function readBaseline() {
    const loaded = loadBaseline({
        file: BASELINE,
        allowMissing: true,
        project: (doc) => (doc && typeof doc.entries === "object" ? doc.entries : {}),
    });
    return loaded.ok ? loaded.entries : {};
}

// Findings are counted per (file, function, call); the engine compares that map
// against the stored one and returns `growth` in scan order so the printed
// FAIL lines stay in the order they have always been printed.
function compare(findings, baseline) {
    const current = group(findings);
    const d = diff(baseline, current);
    return {
        current,
        over: d.growth.map((item) => ({
            key: item.key,
            count: item.count,
            allowed: item.baseline,
        })),
        stale: d.removed.map((item) => item.key),
    };
}

function writeBaselineDoc(findings) {
    const loaded = loadBaseline({
        file: BASELINE,
        allowMissing: true,
        project: (doc) => doc,
    });
    const written = writeBaseline({
        file: BASELINE,
        entries: group(findings),
        plan: { all: true, prune: true, requireEntries: false, reason: "gate rewrite" },
        // Curated prose (the task-1006 note) must survive a rewrite verbatim.
        extras: extractExtras(loaded.ok ? loaded.doc : null),
    });
    if (!written.wrote) return { error: written.reason, exitCode: written.exitCode };
    return { count: Object.keys(written.entries).length };
}

function runSelftest() {
    const dir = mkdtempSync(join(tmpdir(), "xh-write-invalidate-"));
    try {
        const good = join(dir, "good.ts");
        const bad = join(dir, "bad.ts");
        writeFileSync(
            good,
            [
                "async function saveThing() {",
                "    await api.updateThing({ id: 'x' });",
                "    await loadThings();",
                "}",
            ].join("\n"),
        );
        writeFileSync(
            bad,
            [
                "async function saveThing() {",
                "    await api.updateThing({ id: 'x' });",
                "    toast.success('done');",
                "}",
            ].join("\n"),
        );
        const goodFindings = scanText("good.ts", readFileSync(good, "utf8"), {
            allowAnyName: true,
        });
        const badFindings = scanText("bad.ts", readFileSync(bad, "utf8"), {
            allowAnyName: true,
        });
        const checks = [
            ["good fixture has no findings", goodFindings.length === 0],
            ["bad fixture reports one finding", badFindings.length === 1],
            [
                "bad fixture names the call",
                badFindings[0]?.call === "api.updateThing" &&
                    badFindings[0]?.function === "saveThing",
            ],
        ];
        // 反证：同一「坏」文件补上读面刷新后必须消失。
        const repairedFindings = scanText(
            "bad.ts",
            readFileSync(bad, "utf8").replace("toast.success('done');", "await loadThings();"),
            { allowAnyName: true },
        );
        checks.push(["repair removes the finding", repairedFindings.length === 0]);
        // ratchet：基线 1 允许 1，基线 0 则拒绝同一条。
        checks.push([
            "baseline blocks an unregistered finding",
            compare(badFindings, {}).over.length === 1,
        ]);
        checks.push([
            "baseline accepts a registered finding",
            compare(badFindings, group(badFindings)).over.length === 0,
        ]);
        // 反证：提取式失效（分片里抽不到任何方法名）必须报错退出，而不是静默放行。
        const blindDir = join(dir, "api-blind");
        mkdirSync(blindDir, { recursive: true });
        writeFileSync(
            join(blindDir, "barrel.ts"),
            "export const api = { ...authApi, ...sessionApi };\n",
        );
        const blind = collectHttpMethodNames(blindDir);
        const blindError = httpMethodsError(blind.names);
        checks.push([
            "empty method extraction is a hard error (exit 2)",
            blind.names.size === 0 &&
                blindError !== null &&
                blindError.startsWith("E_HTTP_METHODS_EMPTY"),
        ]);
        // task-1073 ①：对象/类方法简写里的写调用 + 全文件后面有刷新 ⇒ 必须仍报 finding，
        // 且 owner 名是方法名（旧实现把它算进 top-level 后用全文判据，会被这个刷新放过）。
        const methodShorthand = join(dir, "method-shorthand.ts");
        writeFileSync(
            methodShorthand,
            [
                "export const store = defineStore('tasks', {",
                "    actions: {",
                "        async createTask(body): Promise<Task> {",
                "            const created = await api.createTask(body);",
                "            upsert(created);",
                "            return created;",
                "        },",
                "        async loadTasks(): Promise<void> {",
                "            await refreshTasks();",
                "        },",
                "    },",
                "});",
            ].join("\n"),
        );
        const shorthandFindings = scanText(
            "method-shorthand.ts",
            readFileSync(methodShorthand, "utf8"),
            {
                allowAnyName: true,
            },
        );
        checks.push([
            "object method shorthand gets a real owner name (not top-level)",
            shorthandFindings.length === 1 && shorthandFindings[0].function === "createTask",
        ]);
        checks.push([
            "a refresh in a *sibling* method no longer excuses the write",
            shorthandFindings.length === 1,
        ]);
        // task-1073 ②：控制流关键字不得冒充 owner 名（Lead 实测裸 `name(...)` 分支会 21→36 findings）。
        const controlFlow = join(dir, "control-flow.ts");
        writeFileSync(
            controlFlow,
            [
                "async function saveThing(x: unknown) {",
                "    if (x) {",
                "        for (const item of []) {",
                "            await api.updateThing(item);",
                "        }",
                "    }",
                "}",
            ].join("\n"),
        );
        const controlFindings = scanText("control-flow.ts", readFileSync(controlFlow, "utf8"), {
            allowAnyName: true,
        });
        checks.push([
            "if/for are never reported as the owner name",
            controlFindings.length === 1 && controlFindings[0].function === "saveThing",
        ]);
        // task-1073 ③：签名段必须吃一层嵌套括号（参数默认值里的 `t("…")`），否则归不了属。
        const nestedSignature = join(dir, "nested-signature.ts");
        writeFileSync(
            nestedSignature,
            [
                "async function createSession(",
                '    title = i18n.global.t("workspace.sessionDefaultTitle"),',
                "): Promise<Session> {",
                "    await api.createSession(title);",
                "}",
            ].join("\n"),
        );
        const nestedSpans = functionSpans(stripComments(readFileSync(nestedSignature, "utf8")));
        checks.push([
            "multi-line signature with nested parens is recognised",
            nestedSpans.some((span) => span.name === "createSession"),
        ]);
        // task-1073 ④：确实取不到归属时，top-level 必须是**可见 finding**，不是静默放行。
        const topLevel = join(dir, "top-level.ts");
        writeFileSync(
            topLevel,
            [
                "await api.updateThing(id);",
                "async function elsewhere() {",
                "    await loadThings();",
                "}",
            ].join("\n"),
        );
        const topLevelFindings = scanText("top-level.ts", readFileSync(topLevel, "utf8"), {
            allowAnyName: true,
        });
        checks.push([
            "unowned write is reported as top-level instead of silently passing",
            topLevelFindings.length === 1 && topLevelFindings[0].function === "top-level",
        ]);
        // task-1073 ⑤：委托刷新必须带「定义点证据」，且删掉定义体内的刷新后委托立即失效。
        // 每个被采纳的委托各一例，用例名点名 helper —— 这是白名单不退化成第二个假绿的唯一手段。
        const upsertSource = [
            "async function upsert(task: Task) {",
            "    tasks.value.splice(0, 0, task);",
            "}",
            "export const useTasks = defineStore('tasks', () => {",
            "    async function createTask(body: TaskInput) {",
            "        const created = await api.createTask(body);",
            "        upsert(created);",
            "    }",
            "    return { createTask };",
            "});",
        ].join("\n");
        checks.push([
            "upsert: collection mutation in its body is accepted as a delegate refresh",
            scanText("delegate-upsert.ts", upsertSource, { allowAnyName: true }).length === 0,
        ]);
        const upsertBroken = scanText(
            "delegate-upsert.ts",
            upsertSource.replace("    tasks.value.splice(0, 0, task);\n", ""),
            { allowAnyName: true },
        );
        checks.push([
            "upsert: deleting its internal refresh turns the gate red again",
            upsertBroken.length === 1 && upsertBroken[0].function === "createTask",
        ]);
        const refetchSource = [
            "async function refetch(id: string) {",
            "    const snapshot = await api.getChatRunGuidance(id);",
            "    guidance.value = snapshot;",
            "}",
            "async function submit(payload: Payload) {",
            "    await api.submitChatRunGuidance(payload);",
            "    await refetch(payload.runId);",
            "}",
        ].join("\n");
        checks.push([
            "refetch: response bound into a ref is accepted as a delegate refresh",
            scanText("delegate-refetch.ts", refetchSource).length === 0,
        ]);
        const refetchBroken = scanText(
            "delegate-refetch.ts",
            refetchSource.replace("    guidance.value = snapshot;\n", ""),
        );
        checks.push([
            "refetch: deleting its internal refresh turns the gate red again",
            refetchBroken.length === 1 && refetchBroken[0].function === "submit",
        ]);
        // 跨模块白名单：定义体重新验证。用它自己的登记行号造一份合成定义（:232 定义 / :239 刷新）。
        const crossEntry = CROSS_MODULE_DELEGATES[0];
        const beforeDef = Array.from({ length: crossEntry.line - 1 }, () => "").join("\n");
        const crossBody = [
            "function addWorkspacelessSession(input) {",
            "    sessions.push(input);",
            "    if (!input) return;",
            "    logger.info('queued');",
            "    const next = select(input);",
            "    notify(next);",
            "    // refresh read views",
            "    invalidateReadViews();",
            "}",
        ];
        const crossSource = beforeDef + "\n" + crossBody.join("\n");
        checks.push([
            "addWorkspacelessSession: cross-module delegate definition point verifies",
            verifyCrossModuleDelegates(new Map([["src/stores/session.ts", crossSource]])).length ===
                0,
        ]);
        const crossBroken = crossSource.replace("    invalidateReadViews();", "    noop();");
        const crossProblems = verifyCrossModuleDelegates(
            new Map([["src/stores/session.ts", crossBroken]]),
        );
        checks.push([
            "addWorkspacelessSession: deleting its internal refresh fails verification",
            crossProblems.length === 1 && crossProblems[0].includes("addWorkspacelessSession"),
        ]);
        // 误判防护：`state.loaded = true` 里的 `loaded` 只是字段名，不能让 apply 混成委托。
        checks.push([
            "a bare `loaded` field assignment never counts as a refresh call",
            !delegateQualifies("function apply(state, result) { state.loaded = true; }"),
        ]);
        // task-1073 (b-3)：逐字段投影 helper —— 实参是本次 `await api.*` 的返回值变量，
        // 且体内 ≥2 行同名字段投影。三条：正例、删一行即撤销、非 api 绑定不算。
        const projectionSource = [
            "function applyProjection(state: ViewState, result: ApiState): void {",
            "    state.tier = result.tier;",
            "    state.source = result.source;",
            "    state.loaded = true;",
            "}",
            "async function change(sessionId: string, participantId: string) {",
            "    const result = await api.updateSessionParticipant(sessionId, participantId, {});",
            "    applyProjection(state, result);",
            "}",
        ].join("\n");
        checks.push([
            "b-3: a field-projection helper fed by the api result is a delegate refresh",
            scanText("projection-delegate.ts", projectionSource).length === 0,
        ]);
        const projectionBroken = scanText(
            "projection-delegate.ts",
            projectionSource.replace("    state.source = result.source;\n", ""),
        );
        checks.push([
            "b-3: deleting one field projection revokes the delegate (red again)",
            projectionBroken.length === 1 && projectionBroken[0].function === "change",
        ]);
        const projectionUnbound = [
            "function applyProjection(state: ViewState, result: ApiState): void {",
            "    state.tier = result.tier;",
            "    state.source = result.source;",
            "}",
            "async function change(sessionId: string, participantId: string) {",
            "    const result = await api.updateSessionParticipant(sessionId, participantId, {});",
            "    const other = { tier, source: 'none' };",
            "    applyProjection(state, other);",
            "}",
        ].join("\n");
        const unboundFindings = scanText("projection-unbound.ts", projectionUnbound);
        checks.push([
            "b-3: the same helper fed by a non-api value is not a delegate",
            unboundFindings.length === 1 && unboundFindings[0].function === "change",
        ]);
        // (b-1b)：集合整体替换为自身 filter 结果，等价于就地失效；写错误态必须不中招。
        const replaceSource = [
            "async function dropOne(id: string) {",
            "    await api.deleteMyAgentMemory(principal, id);",
            "    rows.value = rows.value.filter((row) => row.id !== id);",
            "}",
        ].join("\n");
        checks.push([
            "b-1b: `x.value = x.value.filter(...)` counts as a read-view invalidation",
            scanText("replace.ts", replaceSource, { allowAnyName: true }).length === 0,
        ]);
        const errorOnlySource = [
            "async function dropOne(id: string) {",
            "    await api.deleteMyAgentMemory(principal, id);",
            "    state.error = message;",
            "}",
        ].join("\n");
        checks.push([
            "b-1b: a single-field error assignment is never a refresh",
            scanText("error-only.ts", errorOnlySource, { allowAnyName: true }).length === 1,
        ]);
        // (d)：服务端重读 + 吸收。两条必须同时成立；只有读、只有写都不算。
        const rereadSource = [
            "async function probe(id: string) {",
            "    await api.updateSessionParticipant(sessionId, id, {});",
            "    applySnapshot(await api.getSessionParticipants(sessionId));",
            "}",
        ].join("\n");
        checks.push([
            "(d) server re-read + absorb into view state counts as an invalidation",
            scanText("reread.ts", rereadSource).length === 0,
        ]);
        const readOnlySource = [
            "async function probe(id: string) {",
            "    await api.updateSessionParticipant(sessionId, id, {});",
            "    await api.getSessionParticipants(sessionId);",
            "}",
        ].join("\n");
        checks.push([
            "(d) a bare server read with no absorption is not a refresh",
            scanText("read-only.ts", readOnlySource).length === 1,
        ]);
        // (b-1c)：同一 ref 的不可变合并（展开自身再写回）。
        const mergeSource = [
            "async function drop(id: string) {",
            "    await api.removeThing(id);",
            "    state.ref.value = { ...state.ref.value, rows: state.ref.value.rows.filter((r) => r.id !== id) };",
            "}",
        ].join("\n");
        checks.push([
            "(b-1c) spreading the same ref back into itself counts as an invalidation",
            scanText("merge.ts", mergeSource, { allowAnyName: true }).length === 0,
        ]);
        const otherRefSource = [
            "async function drop(id: string) {",
            "    await api.removeThing(id);",
            "    state.ref.value = { ...other.ref.value, rows: other.ref.value.rows };",
            "}",
        ].join("\n");
        checks.push([
            "(b-1c) merging a *different* ref is not an invalidation of this one",
            scanText("other-ref.ts", otherRefSource, { allowAnyName: true }).length === 1,
        ]);
        let failed = 0;
        for (const [label, ok] of checks) {
            if (!ok) {
                failed += 1;
                console.error("FAIL " + label);
            }
        }
        if (failed > 0) {
            console.error(`selftest failed: ${failed}/${checks.length}`);
            return 1;
        }
        console.log(`selftest PASS (${checks.length} cases)`);
        return 0;
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
}

function main() {
    const args = process.argv.slice(2);
    if (args.includes("--selftest")) return runSelftest();
    const methodsError = httpMethodsError(HTTP_METHODS);
    if (methodsError) {
        console.error(methodsError);
        return 2;
    }
    const json = args.includes("--json");
    const write = args.includes("--write-baseline");
    const roots = args.filter((arg) => !arg.startsWith("--"));
    const files = collectFiles(roots.length > 0 ? roots : ["src"]);
    // 空集守卫（task-1109）：`files=0` 与「全绿」在读数上同形 —— 1072 的根因就是
    // 「没扫到东西」被读成「没发现问题」。这条必须打在读数输出之前。
    if (files.length === 0) {
        console.error(
            "FAIL E_NOTHING_SCANNED: files=0（一个源文件都没扫到）⇒ 什么都没检查到不等于通过" +
                "（根：" +
                (roots.length > 0 ? roots.join(", ") : "src") +
                "）",
        );
        return 1;
    }
    // 先读全文：跨模块白名单要按「定义点」复核，必须能看到被定义文件本身。
    const texts = new Map();
    for (const file of files) {
        texts.set(relative(ROOT, file).replace(/\\/g, "/"), readFileSync(file, "utf8"));
    }
    // 白名单条目失效（定义被删/刷新被摘掉）⇒ 硬失败，绝不退化成「不认识这个名字就算了」。
    const crossProblems = verifyCrossModuleDelegates(texts);
    if (crossProblems.length > 0) {
        console.error("E_DELEGATE_UNVERIFIED: 跨模块委托白名单有条目验不过定义点 ⇒ 委托判据已失效");
        for (const problem of crossProblems) console.error("  - " + problem);
        return 2;
    }
    // 事件委托同理：宿主绑定/handler 刷新被删 ⇒ 硬失败，不允许静默退化成「认识 emit」。
    const emitProblems = verifyEmitDelegates(texts);
    if (emitProblems.length > 0) {
        console.error(
            "E_EMIT_DELEGATE_UNVERIFIED: 事件委托白名单有条目验不过宿主链路 ⇒ emit 后无人刷新",
        );
        for (const problem of emitProblems) console.error("  - " + problem);
        return 2;
    }
    const crossNames = new Set(CROSS_MODULE_DELEGATES.map((entry) => entry.name));
    globalThis.DELEGATE_USES = [];
    const findings = [];
    for (const [display, raw] of texts) {
        const details = delegateDetails(stripComments(raw));
        const names = new Set([...details.qualified.keys(), ...crossNames]);
        const emitForFile = EMIT_DELEGATES.filter((entry) => entry.file === display);
        findings.push(
            ...scanText(display, raw, {
                delegateNames: names,
                projectionDelegates: details.projection,
                emitDelegates: emitForFile,
            }),
        );
    }
    if (write) {
        const written = writeBaselineDoc(findings);
        if (written.error) {
            console.error(`FAIL refusing to rewrite baseline: ${written.error}`);
            return written.exitCode;
        }
        console.log(`baseline written: ${written.count} entries (${findings.length} findings)`);
        return 0;
    }
    const baseline = readBaseline();
    const result = compare(findings, baseline);
    // 第二种失明形态（task-1109）：基线条目一条都没命中 ⇒ 20 条全 STALE。
    // 这与「扫描集为空」是同一件事的另一种读数（扫描面偏了同样会全 STALE），
    // 所以同样报红，而不是只打 STALE 就 exit 0。
    const baselineTotal = Object.keys(baseline).length;
    const allStale = baselineTotal > 0 && result.stale.length === baselineTotal;
    // 顶层（取不到函数归属）写调用必须是**可计数信号**，不再靠全文宽松静默放行。
    const topLevelN = findings.filter((finding) => finding.function === "top-level").length;
    // 委托放行必须可数、可回溯：`delegates=` 放行了几处、`registered=`/`verified=` 白名单规模。
    const delegateUses = globalThis.DELEGATE_USES;
    if (json)
        console.log(
            JSON.stringify(
                {
                    methods: HTTP_METHODS.size,
                    apiShards: API_METHODS.files,
                    files: files.length,
                    topLevelN,
                    delegates: delegateUses.length,
                    delegateRegistered: CROSS_MODULE_DELEGATES.length,
                    delegateVerified: crossNames.size,
                    emitDelegateRegistered: EMIT_DELEGATES.length,
                    delegateUses,
                    findings,
                    ...result,
                },
                null,
                2,
            ),
        );
    else {
        console.log(
            `write-invalidate: ${findings.length} findings / ${Object.keys(baseline).length} baseline entries` +
                ` (methods=${HTTP_METHODS.size}, apiShards=${API_METHODS.files}, files=${files.length},` +
                ` top_level_n=${topLevelN}, delegates=${delegateUses.length},` +
                ` registered=${CROSS_MODULE_DELEGATES.length}, verified=${crossNames.size},` +
                ` emitRegistered=${EMIT_DELEGATES.length})`,
        );
        for (const use of delegateUses) {
            console.log(
                `DELEGATED ${use.file}:${use.line} ${use.function}|${use.call} via=${use.via.join(",")}`,
            );
        }
        for (const item of result.over) {
            console.log(`FAIL ${item.key} (+${item.count - item.allowed})`);
        }
        for (const item of result.stale) console.log(`STALE ${item}`);
    }
    if (allStale) {
        console.error(
            "FAIL E_BASELINE_ALL_STALE: " +
                result.stale.length +
                "/" +
                baselineTotal +
                " 条基线全部 STALE ⇒ 一条都没命中，扫描面或调用点归属已失效" +
                "（这不是「都修好了」，是这个门没在看该看的东西）",
        );
        return 1;
    }
    if (result.over.length > 0) return 1;
    return 0;
}

process.exitCode = main();
