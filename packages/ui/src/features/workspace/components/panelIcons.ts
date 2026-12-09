import {
    Activity,
    ClipboardList,
    FileCode2,
    FolderTree,
    GitCompare,
    Network,
    Settings2,
    Users,
    type LucideIcon,
} from "@lucide/vue";

/**
 * task-1534：面板 view → 图标（选择器与完整列表**共用一份**）。
 *
 * <p>为什么单独成文件：磁贴网格与 `…` 列表是两个组件，各写一份映射必然漂移
 * （同一面板在两处显示不同图标 = 用户以为是两个东西）。键值域取注册表的 view，
 * 未登记的 view 回落到中性图标，**不因此少画一项**。</p>
 */
const PANEL_ICONS: Readonly<Record<string, LucideIcon>> = {
    files: FolderTree,
    code: FileCode2,
    changes: GitCompare,
    monitor: Activity,
    members: Users,
    delegation: Network,
    "session-config": Settings2,
    audit: ClipboardList,
};

export const FALLBACK_PANEL_ICON: LucideIcon = FileCode2;

export function panelIconOf(view: string): LucideIcon {
    return PANEL_ICONS[view] ?? FALLBACK_PANEL_ICON;
}
