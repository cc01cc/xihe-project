import { computed, onBeforeUnmount, watch, type Ref } from "vue";
import type {
    useWorkspaceLayout,
    WorkbenchSqueezeDemand,
} from "../../../composables/useWorkspaceLayout";
import {
    clampDockWidth,
    computeWorkbenchSqueeze,
    dockWidthLimit,
    type WorkbenchSqueezeResult,
} from "../../../lib/workbenchGeometry";

type LayoutOwner = ReturnType<typeof useWorkspaceLayout> | null;

interface WorkbenchDockGeometryOptions {
    /** `layout.dockWidth` —— 持久值；渲染时再按容器上限 clamp。 */
    storedDockWidth: () => number;
    storedDockFocus: () => boolean;
    dockOpen: Ref<boolean>;
    chromeOverheadMeasured: Ref<number>;
    /** task-1513：工作台行宽实测值（0 = 尚未量到，回落到几何 owner 的派生值）。 */
    workbenchWidthMeasured: Ref<number>;
    viewportWidth: Ref<number>;
    layoutOwner: LayoutOwner;
}

/**
 * task-1513：右栏宽度上限按容器可用宽度求值，不再固定 480。
 *
 * - `rowWidth` 由几何 owner 给（**导航保持当前宽度**后的工作台行宽）；隔离挂载退回 viewport。
 * - 右栏扩张只吃中栏：`dockWidthMax = rowWidth − MAIN_USABLE_MIN_WIDTH(320)`，到线即停；
 *   导航列不参与这个预算，拖拽/放大过程中宽度不变（2026-11-28 用户硬约束）。
 * - `effectiveDockWidth` 只做**渲染 clamp**，不写回 `dockWidth`：窗口临时变窄不会把
 *   用户的大宽度记忆永久改小。
 *
 * 注（用户 2026-11-28 更正）：中栏没有折叠入口；右栏的放大/最大化由 `focus` 的
 * CSS `flex-1` 直接占满行宽，不走这里的宽度 clamp。
 *
 * <p>task-158：**焦点态也必须发布 demand** —— 焦点只改「谁占满这一行」，不改「这一行有多宽」。
 * 旧行为是 focus 时 `return null`，理由是 D26-04 时代「主列不参与布局 ⇒ 没有东西要保护」。
 * 但模型除「保护主列」之外还输出**导航面板是否让位**，那是行宽的分配决定、与主列可见性无关；
 * 整段释放会连让位一起撤销。1440 档实测（2026-11-17，ui-41）：进 focus 前导航已让位
 * （渲染 57.03、模型 `navYielded=true`），释放后回涨 **280.36px**（57.03 → 337.39）⇒
 * 被「放大」的右栏反而少了同样多的宽度（1316.97 → 1036.61）。因此焦点与常态发布**同一个**
 * demand：模型输入不变 ⇒ `navYielded` / `navPanelWidth` / 主列宽（含是否破 640）都不变。</p>
 */
export function useWorkbenchDockGeometry(options: WorkbenchDockGeometryOptions) {
    const dockFocus = computed(() => options.dockOpen.value && options.storedDockFocus());
    const rowWidth = computed(() => {
        if (options.workbenchWidthMeasured.value > 0) {
            return options.workbenchWidthMeasured.value;
        }
        return options.layoutOwner?.workbenchWidth.value ?? (options.viewportWidth.value || 0);
    });
    const dockWidthMax = computed(() => dockWidthLimit({ rowWidth: rowWidth.value }));
    const effectiveDockWidth = computed(() =>
        clampDockWidth(options.storedDockWidth(), dockWidthMax.value),
    );

    /**
     * What the workbench needs from the geometry owner — **focus-independent** (task-158).
     * `allowNavYield: false`：右栏宽度决策不驱动导航让位（2026-11-28 硬约束）。
     */
    const demand = computed<WorkbenchSqueezeDemand>(() => ({
        allowNavYield: false,
        chromeOverheadMeasured: options.chromeOverheadMeasured.value,
        dockWidth: effectiveDockWidth.value,
        dockOpen: options.dockOpen.value,
    }));

    watch(demand, (value) => options.layoutOwner?.setWorkbenchDemand(value), { immediate: true });
    onBeforeUnmount(() => options.layoutOwner?.setWorkbenchDemand(null));

    /**
     * 无 provider 的兜底（隔离单测）：同一个纯函数，但没有导航面板可让（`navPanelWidth: 0`）。
     * task-158 起没有「焦点态免挤压」的分支 —— demand 与焦点无关，兜底自然同口径。
     */
    const fallbackSqueeze = computed<WorkbenchSqueezeResult>(() =>
        computeWorkbenchSqueeze({
            workbenchWidth: options.viewportWidth.value || 0,
            ...demand.value,
            navPanelWidth: 0,
        }),
    );

    return { dockFocus, dockWidthMax, effectiveDockWidth, fallbackSqueeze };
}
