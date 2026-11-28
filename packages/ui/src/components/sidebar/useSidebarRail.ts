import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from "vue";
import { NAV_WIDTH_MIN, RAIL_WIDTH } from "../../composables/useWorkspaceLayout";

/** splitter panel #1 的最小像素宽 = 固定 rail + 展开面板最小宽。 */
export const NAV_PANEL_MIN_WIDTH = RAIL_WIDTH + NAV_WIDTH_MIN;

interface SidebarRailOptions {
    asideRef: Ref<HTMLElement | null>;
    isMobile: () => boolean;
    open: () => boolean;
    width: () => number;
    resizing: () => boolean;
    /** 宽度已经落到 rail 档但 `open` 还是 true 时，让壳层把 panel 收到 RAIL_WIDTH。 */
    onCollapse: () => void;
}

/**
 * task-1469 / task-1485：桌面导航面板的 rail 判定。
 *
 * <p>只看 `open` 不够 —— reka 会把面板塌到 `collapsed-size` 而不改 `open`
 * （拖到 rail / 视口把面板压到 min 以下）。实际宽度必须参与排版判定，否则 56px
 * 面板仍走展开态（每行一个字竖排）。</p>
 *
 * <p>task-1485 两条边界：① 用 border-box 而不是 content-box —— aside 有 1px 右边框，
 * min 档（56 + 220 = 276）的 contentRect 是 275，会误判进 rail；② 非拖拽态先看父级
 * splitter group 宽度：容器放得下导航目标宽时，窄只是 GlobalRail 让位的瞬时挤压，
 * 不能把 `open` 收回 false（否则折叠 GlobalRail 会把工作台导航降级成 rail）。</p>
 */
export function useSidebarRail(options: SidebarRailOptions) {
    const renderedWidth = ref(0);
    const containerWidth = ref(0);
    /** rail 的展开请求有一个「等宽度回来」窗口，避免 56px 时又判回 rail。 */
    const expandingFromRail = ref(false);
    let widthObserver: ResizeObserver | null = null;
    let containerObserver: ResizeObserver | null = null;

    onMounted(() => {
        if (typeof ResizeObserver === "undefined" || !options.asideRef.value) return;
        widthObserver = new ResizeObserver((entries) => {
            const entry = entries[0];
            const width = entry?.borderBoxSize?.[0]?.inlineSize ?? entry?.contentRect.width ?? 0;
            if (width > 0) renderedWidth.value = width;
        });
        widthObserver.observe(options.asideRef.value);

        const container = options.asideRef.value.parentElement;
        if (container) {
            containerObserver = new ResizeObserver((entries) => {
                containerWidth.value = entries[0]?.contentRect.width ?? 0;
            });
            containerObserver.observe(container);
        }
    });

    onBeforeUnmount(() => {
        widthObserver?.disconnect();
        containerObserver?.disconnect();
    });

    const railByWidth = computed(() => {
        if (options.isMobile() || !options.open() || renderedWidth.value <= 0) return false;
        // 拖拽中按实时宽度（reka 会经过 <276 的中间态）。
        if (options.resizing()) return renderedWidth.value < NAV_PANEL_MIN_WIDTH;
        // rail 的展开按钮已发出 expand：先别把内容收回 rail，等宽度回来。
        if (expandingFromRail.value) return false;
        // 已经落在 rail 档（56/57）：内容必须继续按 rail 排版，不能把展开正文塞回 56。
        if (renderedWidth.value <= RAIL_WIDTH + 1) return true;
        // 非拖拽先看容器：放得下导航目标宽 ⇒ 窄只是瞬时挤压，不降级。
        const target = RAIL_WIDTH + options.width();
        return containerWidth.value > 0 && containerWidth.value < target;
    });

    watch(renderedWidth, (width) => {
        if (width >= NAV_PANEL_MIN_WIDTH) expandingFromRail.value = false;
    });

    /**
     * 容器真的放不下导航目标宽时才把 `open` 收回 false。拖拽中不写 `open`
     * （pointerup 前卸载抓手会让 release 永远收不到）；GlobalRail 的瞬时挤压
     * 由上面的 `containerWidth` 判据排除。
     */
    watch(
        () => railByWidth.value && !options.resizing(),
        (shouldCollapse) => {
            if (shouldCollapse) options.onCollapse();
        },
        { flush: "post" },
    );

    function beginExpand(): void {
        expandingFromRail.value = true;
    }

    return { railByWidth, beginExpand };
}
