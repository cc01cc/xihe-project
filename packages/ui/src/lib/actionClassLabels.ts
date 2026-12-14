/**
 * 动作类别（`actionClass`）的展示名词表。
 *
 * <p>canonical 值（`read` / `write` / `MANAGE_ROLES` / `cap:workspace:admin` / `mcp:<server>`）
 * 只用于 API 与审计。设置区、审批弹窗、工具面直接把字段印到界面上，等于把机器标识
 * 端给用户 —— `check-atom-display` 拦的就是这个形态（mustache 里 `.actionClass`
 * 没有本地化入口）。</p>
 *
 * <p>两层求值：能力原子先走 `permissionAtomLabels#formatPermissionAtom`（登记过的给中文名），
 * 没登记再查动作动词词表（`read`/`write`/…）；两者都不命中就回退原码 ——
 * 诚实优先，不猜、不编名字。</p>
 */
import type { RuntimeTranslate } from "../i18n/useT";

import { formatPermissionAtom } from "./permissionAtomLabels";

/** 动作动词（CP 的 action-class 目录口径）。未登记的值回退原码。 */
const ACTION_VERB_KEYS: Record<string, string> = {
    read: "common.actionClassRead",
    write: "common.actionClassWrite",
    delete: "common.actionClassDelete",
    manage: "common.actionClassManage",
    execute: "common.actionClassExecute",
};

/**
 * 展示用动作名：能力原子 → 中文名，动词 → 词表，其余原样返回。
 *
 * <p>`check-atom-display` 的判据要求模板里出现本地化入口；各组件按需包一层
 * `actionLabel(value)` 再在 mustache 里调用它。</p>
 */
export function actionClassLabel(
    value: string | null | undefined,
    translate: RuntimeTranslate,
): string {
    const code = (value ?? "").trim();
    if (!code) return "";
    const atomLabel = formatPermissionAtom(code, translate);
    if (atomLabel !== code) return atomLabel;
    const verbKey = ACTION_VERB_KEYS[code.toLowerCase()];
    return verbKey ? translate(verbKey) : code;
}
