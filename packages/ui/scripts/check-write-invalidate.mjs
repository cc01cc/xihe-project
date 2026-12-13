#!/usr/bin/env node
/**
 * 写后失效普查门。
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
 * <p><b>基线条目必须仍成立</b>：某条基线条目在当前树上找不到对应写调用（STALE）⇒
 * `E_BASELINE_STALE` + exit 1，不再只是打印一行 STALE。理由：它代表「这条短路已修好」，
 * 条目留着的后果是门对那个调用点从此再也不报警。全部 STALE 另报 `E_BASELINE_ALL_STALE`。</p>
 *
 * <p><b>方法名来源</b>：`HTTP_METHODS` 从 `src/composables/api/*.ts` 分片派生
 * （`api.ts` 只剩 re-export barrel）。提取为空 ⇒ `E_HTTP_METHODS_EMPTY` + exit 2，
 * 禁止静默退化成「只看动词」，否则门失明与门通过无法在读数上区分。</p>
 *
 * <p><b>已知盲区（诚实登记）</b>：① 不建 AST，「同一函数」用括号配对近似，跨函数把刷新写在
 * 调用方不算命中（那正是本门要咬的形态）；② 只认 `api.*` 与 `apiPost`，别的 HTTP 封装不在
 * 判据内；③ 刷新记号是词法判据，不验证它真的打到了对应读面。</p>
 *
 * <p><b>函数归属</b>：`FUNCTION_START` 认三类形态 —— 具名 `function`、
 * `const name = (…) => {`、以及**对象/类方法简写** `name(…): T {`（Pinia
 * `defineStore({ actions: { … } })` 与拆分后的 `sessionRun.ts` 都落在第三类）。
 * 方法简写分支必须过 `CONTROL_KEYWORDS` 黑名单：裸 `name(...)` 形态与 `if (`/`for (`/
 * `switch (` 无法区分，误当 owner 会把归属改名成关键字、制造假 FAIL（实测 21→36 findings）。
 * 确实取不到 owner 时**不再退回全文宽松判据**，而是记一条 `top-level` finding 并在汇总行
 * 打印 `top_level_n=`，让「判据被放松」这件事在读数上可见。</p>
 *
 * 用法：
 *   node scripts/check-write-invalidate.mjs [--json] [--write-baseline] [--selftest] [路径…]
 * 退出码：0 通过（findings ≤ baseline 且无 stale）/ 1 新增、超基线或基线含已消失条目
 *         / 2 用法或环境错误 / selftest 不符 1。
 */
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { CROSS_MODULE_DELEGATES, delegateQualifies } from "./lib/write-invalidate/rules1.mjs";
import {
    collectHttpMethodNames,
    functionSpans,
    httpMethodsError,
    stripComments,
    verifyCrossModuleDelegates,
} from "./lib/write-invalidate/rules2.mjs";
import { compare, group, scanText } from "./lib/write-invalidate/core.mjs";
import { main } from "./lib/write-invalidate/cli.mjs";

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
        // ①：对象/类方法简写里的写调用 + 全文件后面有刷新 ⇒ 必须仍报 finding，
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
        // ②：控制流关键字不得冒充 owner 名（实测裸 `name(...)` 分支会 21→36 findings）。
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
        // ③：签名段必须吃一层嵌套括号（参数默认值里的 `t("…")`），否则归不了属。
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
        // ④：确实取不到归属时，top-level 必须是**可见 finding**，不是静默放行。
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
        // ⑤：委托刷新必须带「定义点证据」，且删掉定义体内的刷新后委托立即失效。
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
        // (b-3)：逐字段投影 helper —— 实参是本次 `await api.*` 的返回值变量，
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

process.exitCode = main(runSelftest);
