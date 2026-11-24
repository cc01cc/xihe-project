/**
 * 环境页枚举文案的注入点（task-1069）。
 *
 * <p>**为什么只有一层薄壳**：`lib/environmentLabels.ts` 刻意不 import `vue-i18n`
 * （纯查表 + 注入 `t`，可单测）。但视图侧每个组件都要现取 `t`，逐个写
 * `createEnvironmentLabels(t)` 会把同一个约定重复 8 遍。这里收敛成一次调用。</p>
 *
 * <p>词值仍在**渲染期求值**（工厂返回的是闭包，不是常量），所以切语言不会把界面冻结在挂载时
 * 的语言 —— 这条是原文件 `task-47` 的教训，口径未变。</p>
 */
import { useI18n } from "vue-i18n";
import { createEnvironmentLabels } from "../lib/environmentLabels";

export function useEnvironmentLabels() {
    const { t } = useI18n();
    return createEnvironmentLabels(t);
}
