/**
 * write-invalidate 的模式常量、委托识别与读侧规则。
 *
 * <p>由 `check-write-invalidate.mjs` 拆分而来。
 */
import { join, resolve } from "node:path";

export const ROOT = resolve(import.meta.dirname, "..", "..", "..");
export const BASELINE = join(ROOT, "scripts", "write-invalidate-baseline.json");
export const SKIP = new Set([
    "node_modules",
    "dist",
    ".tmp",
    "test-results",
    "e2e-results",
    ".git",
]);
export const EXT = /\.(ts|tsx|mts|cts|vue)$/;
export const WRITE_CALL = /\bapi\.([A-Za-z0-9_$]+)\s*\(|\bapiPost\s*\(/g;
export const WRITE_VERB =
    /^(create|update|delete|rename|archive|bind|unbind|attach|detach|add|remove|set|put|post|patch|submit|save|publish|revoke|grant|fork|start|stop|cancel|approve|reject|invite|upload|move|copy)/;
export const REFRESH =
    /\b(load[A-Za-z0-9_]*|refresh[A-Za-z0-9_]*|reload[A-Za-z0-9_]*|invalidate[A-Za-z0-9_]*|applySessionRecord|replaceFromServer|upsertSession|readRevision)\b/;

/**
 * 委托刷新（第三条路）。**不扩裸词表**：只有能给出「定义点证据」的委托才算刷新，
 * 且定义体每次扫描都重新验证 ⇒ 把 helper 内部的刷新删掉，门会自动变红，白名单不会烂成
 * 第二个假绿。两类：
 *
 * ① **同文件本地 helper**（`localDelegate`）：调用名在同一文件内**存在同名函数定义**，
 *    且定义体满足 `delegateQualifies`（见该函数的三条判据）。
 * ② **跨模块 store 方法**（`CROSS_MODULE_DELEGATES`）：白名单逐条登记，每条必须写
 *    定义点 `file:line` + 内部刷新行号；扫描时按同一判据**重新验证定义体**，验不过即不认。
 * ③ **逐字段投影 helper**（`projectionDelegate`，裁定 b-3）：调用点把本次
 *    `await api.*` 的返回值变量直接传给 helper，且 helper 体内有 ≥2 行 `A.field = B.field`
 *    的同名字段投影。它是「写响应 → 视图态」的整对象投影，等价于把响应写进读面。
 *    只认「实参就是本次写调用的返回值」，不接受任意局部对象——否则随便一个投影函数
 *    都能替所有写调用背书，白名单会退化成第二个假绿。
 */
// 判据 (b-1)：对 .value 指向的响应式集合做就地变更。
export const REFRESH_MUTATION =
    /[A-Za-z0-9_$.]*\.value\.(?:push|pop|shift|unshift|splice|sort|reverse)\s*\(/;
// 判据 (b-1b)：把 .value 指向的集合**整体替换**成同一集合的派生结果。
// 与「写错误态」的界线在两侧：必须是同一个 `.value` 集合替换为自身的
// filter/concat/slice/map 结果（`myMemories.value = myMemories.value.filter(...)`）。
// `state.error = message` 这类只改单个字段的赋值不匹配，因此不会被误认成刷新。
// 不可变更新在 Vue/Pinia 里同样触发响应式失效，故与 push/splice 等价。
export const REFRESH_REPLACE =
    /[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*\.value\s*=\s*[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*\.value\.(?:filter|concat|slice|map)\s*\(/;
// 判据 (b-1c)：同一 ref 的**不可变合并**。展开自身后再写回，等于用新对象替换读面；
// 反向引用 `\1` 保证两侧是同一个 ref（`state.error = message` 这类不匹配）。
// 加 400 字符上界，避免跨函数把后面的无关更新当成这次写的失效。
export const REFRESH_IMMUTABLE_MERGE =
    /([A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*)\.value\s*=\s*\{\s*\.\.\.\s*\1\.value\b[\s\S]{0,400}?\}/;
// 判据 (b-1d)：不可变合并的同时对子集合做 filter/slice/map 派生（移除/裁剪行）。
export const REFRESH_IMMUTABLE_NESTED = new RegExp(
    String.raw`([A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)*)\.value\s*=\s*\{\s*\.\.\.\s*\1\.value\b` +
        String.raw`[\s\S]{0,400}?\b\1\.value\.(?:[A-Za-z0-9_$]+\.)*` +
        String.raw`(?:filter|concat|slice|map)\s*\(`,
);
// 判据 (b-2)：把 `await api.*` 的响应**整体**写进 ref。
// 只认「响应变量 ⇒ .value 赋值」这一条链路，禁止泛化成「任何 .value 赋值都算刷新」——
// 否则 `problem.value = toOrgWriteProblem(cause)` 这类**写错误态**也会被认成刷新（实测 run() 就会中招）。
export const RESPONSE_BINDING = /(?:const|let)\s+([A-Za-z0-9_$]+)\s*=\s*await\s+api\./g;
// 判据 (b-3) 的体部分：`A.field = B.field`（两侧同名字段）的逐字段投影，按字段名去重计数。
// 只认同名字段，避免 `state.error = message` 这类「写错误态」被算成投影。
export const FIELD_PROJECTION =
    /^\s*([A-Za-z0-9_$.]+)\.([A-Za-z0-9_$]+)\s*=\s*([A-Za-z0-9_$.]+)\.\2\s*;?\s*$/gm;
export const MIN_FIELD_PROJECTIONS = 2;

export function fieldProjectionCount(body) {
    const fields = new Set();
    for (const match of body.matchAll(FIELD_PROJECTION)) fields.add(match[2]);
    return fields.size;
}
/**
 * 跨模块委托白名单。每条 = 定义点 + 内部刷新点，缺任一或定义体验证不通过 ⇒ 不认（并在
 * 全树扫描时报 `E_DELEGATE_UNVERIFIED`，见 `verifyCrossModuleDelegates`）。
 */
export const CROSS_MODULE_DELEGATES = [
    {
        name: "addWorkspacelessSession",
        file: "src/stores/session.ts",
        line: 240,
        // 定义体内部刷新：:247 `invalidateReadViews()`（命中判据 a 的 `invalidate*`）。
        refreshAt: "src/stores/session.ts:247 invalidateReadViews()",
    },
];

/**
 * 事件委托白名单。组件自己不刷新，而是 `emit(<event>)` 把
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
export const EMIT_DELEGATES = [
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
export function delegateQualifies(body) {
    // (a) 体内**调用**了刷新函数。必须带 `(`，否则 `state.loaded = true` 里的 `loaded`
    //     会被 REFRESH 的 `load[A-Za-z0-9_]*` 误命中（实测：sessionTier.ts:85）。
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
export const REFRESH_CALL =
    /\b(?:load|refresh|reload|invalidate)[A-Za-z0-9_]*\s*\(|\b(?:applySessionRecord|replaceFromServer|upsertSession|readRevision)\s*\(|\bon(?:Reload|Refresh|Invalidate)[A-Za-z0-9_]*\s*\(/;

// 判据 (d)：服务端重读并吸收。`probeOne` 这类 helper 名字里没有 load/refresh，
// 但体内确实 `await api.get*/list*` 取回新状态，再 absorb*/set*/apply* 写进读面。
// 必须同时满足「读」与「吸收」两条；只读不写或只写不读都不算刷新，避免放松成裸词。
export const SERVER_READ = /\bawait\s+api\.(?:get|list)[A-Za-z0-9_$]*\s*\(/;
export const ABSORBS_RESULT =
    /\.value\s*=|\b(?:absorb|apply|set|replace|upsert|merge|write)[A-Za-z0-9_$]*\s*\(/;

/**
 * 本文件内的委托定义。用 `functionSpans` 取体，避免把调用当定义。
 * - `qualified`：定义体直接满足 (a)/(b-1)/(b-2) ⇒ 按名字算委托；
 * - `projection`：定义体有 ≥2 个同名字段投影 ⇒ **候选**，还必须在调用点满足 (b-3)
 *   「实参来自本次 `await api.*` 的结果变量」才算委托。
 */
