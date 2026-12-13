#!/usr/bin/env node
/**
 * check:copy-leak —— 面向用户的文案不得出现「审查者形态」的字符串（判据 DEV-011 §14）。
 *
 * 为什么是「正则形态」而不是枚举字符串：
 *   枚举追不上新形态。实测同一页会同时泄露类名 / grep 命令 / openapi.yaml /
 *   文件:行号 / 接口路径，没有一条在预先枚举的清单里。
 *
 * 为什么必须在「渲染文本」上跑，不在 i18n 源上跑（DEV-011 §14.1「在哪些层读」）：
 *   扫源会假阳 —— 源级 66 行命中里绝大多数是注释与已迁走/未挂载的面（实证：
 *   MANAGE_PERSONAL_SKILLS 这类内部标识从源里认得出来，但从未在任何已渲染页面出现）。
 *   所以渲染文本层是**唯一判据层**；i18n 源层只用来定位。
 *
 * 为什么必须有 matrix 文件（DEV-011 §14.3）：
 *   只扫路由默认态会假阴。实测 /resources/skills 默认层是「已迁到工作区设置」提示
 *   （正文 66 字符），面板在 role=tab 之后；据此误判「9 页只有 1 页泄露」，实际 4 面命中。
 *   矩阵落盘 = 下一个人能看出「扫过哪几格」，而不是只有一句「扫了 9 页」。
 *
 * 退出码（与 check:ui-copy 同构的三态）：
 *   0  跑完（--enforce 未给时，有命中也只报；或没有命中）
 *   0  跳过（没有可达的前端实例）—— **默认不判红**，理由见下
 *   1  --enforce 且有命中
 *   2  判不了（--require-stack 给了但没有实例 / 浏览器起不来 / 登录失败 / 矩阵读不出）
 *
 * 为什么「没有实例」默认 exit 0 而不是 2：
 *   本门要接进 mise run lint 的 31 门。lint 是在**没有栈**的环境里跑的，若没有实例就 exit 2，
 *   等于让一个「只在有栈时才有意义」的判据永久红掉 31 门（Lead 2026-11-19 裁定一：基线红则整扇窗作废）。
 *   ⇒ 默认 SKIP 且**大声打印盲区**；需要把它当门用时加 --require-stack（windowed / CI 用这个形态）。
 *   **SKIP 不是通过**：报告里 skipped: true 会落盘，引用时必须写明「本轮未覆盖」。
 *
 * 用法：
 *   node packages/ui/scripts/check-copy-leak.mjs                       # 默认 http://localhost:12640 + 12641
 *   node packages/ui/scripts/check-copy-leak.mjs --url http://127.0.0.1:12650 --api http://127.0.0.1:12651
 *   node packages/ui/scripts/check-copy-leak.mjs --json .tmp/copy-leak.json
 *   node packages/ui/scripts/check-copy-leak.mjs --require-stack --enforce   # 当作阻断门用
 *   node packages/ui/scripts/check-copy-leak.mjs --selftest                    # 纯决策逻辑，10 例
 */

import { classify } from "./lib/copy-leak/core.mjs";
import { main as runMain } from "./lib/copy-leak/cli.mjs";

export {
    A03_ROOT,
    BLIND_SPOTS,
    HERE,
    LEAK_PATTERNS,
    UI_ROOT,
    classify,
    parseArgs,
} from "./lib/copy-leak/core.mjs";
export {
    anchorPortal,
    applyPatterns,
    probe,
    readRoots,
    surveyRoots,
} from "./lib/copy-leak/scan.mjs";
export { main } from "./lib/copy-leak/cli.mjs";

function selftest() {
    const cases = [
        [
            {
                stackReachable: true,
                matrixReadable: true,
                findings: 0,
                enforce: false,
                requireStack: false,
            },
            0,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: true,
                findings: 3,
                enforce: false,
                requireStack: false,
            },
            0,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: true,
                findings: 3,
                enforce: true,
                requireStack: false,
            },
            1,
        ],
        [
            {
                stackReachable: false,
                matrixReadable: true,
                findings: 0,
                enforce: false,
                requireStack: false,
            },
            0,
        ],
        [
            {
                stackReachable: false,
                matrixReadable: true,
                findings: 0,
                enforce: false,
                requireStack: true,
            },
            2,
        ],
        [
            {
                stackReachable: false,
                matrixReadable: true,
                findings: 0,
                enforce: true,
                requireStack: true,
            },
            2,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: false,
                findings: 0,
                enforce: false,
                requireStack: false,
            },
            2,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: true,
                browserError: "x",
                findings: 0,
                enforce: false,
                requireStack: false,
            },
            2,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: true,
                loginError: "x",
                findings: 0,
                enforce: false,
                requireStack: false,
            },
            2,
        ],
        [
            {
                stackReachable: true,
                matrixReadable: true,
                findings: 0,
                enforce: true,
                requireStack: true,
            },
            0,
        ],
    ];
    let bad = 0;
    cases.forEach(([input, want], i) => {
        const got = classify(input).exit;
        const ok = got === want;
        if (!ok) bad++;
        console.log((ok ? "  PASS " : "  FAIL ") + "#" + (i + 1) + " want=" + want + " got=" + got);
    });
    console.log(
        "[copy-leak] selftest " +
            (cases.length - bad) +
            "/" +
            cases.length +
            (bad === 0 ? " 全过" : " 有失败"),
    );
    process.exit(bad === 0 ? 0 : 1);
}

async function main() {
    return runMain(selftest);
}

main().catch((e) => {
    console.error("[copy-leak] 未捕获异常：" + (e && e.stack ? e.stack : e));
    process.exit(2);
});
