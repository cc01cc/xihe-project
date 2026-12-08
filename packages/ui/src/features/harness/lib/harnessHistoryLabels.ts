export type HarnessLocale = "zh" | "en";

type HarnessMessageKey =
    | "pageTitle"
    | "pageSubtitle"
    | "refresh"
    | "loading"
    | "loadFailed"
    | "retry"
    | "emptyTitle"
    | "emptyBody"
    | "detect"
    | "detecting"
    | "preview"
    | "previewing"
    | "import"
    | "importing"
    | "importHint"
    | "detectHint"
    | "importNeedsSource"
    | "chooseSource"
    | "noAdapterKnown"
    | "detectedOnly"
    | "sourceKind"
    | "allSources"
    | "project"
    | "role"
    | "filter"
    | "resetFilters"
    | "statsSources"
    | "statsSessions"
    | "statsMetadata"
    | "statsUnverified"
    | "sessionsTitle"
    | "detectionsTitle"
    | "noSessions"
    | "noDetections"
    | "advancedView"
    | "hideAdvancedView"
    | "normalizedSchema"
    | "projectionDomain"
    | "detectionConfidence"
    | "chunks"
    | "eventsShort"
    | "attachmentsShort"
    | "completeFull"
    | "completePartial"
    | "completeMetadata"
    | "completeUnknown"
    | "unverified"
    | "metadataOnly"
    | "openSession"
    | "backToList"
    | "sessionDetail"
    | "sourceSession"
    | "startedAt"
    | "endedAt"
    | "cwd"
    | "visibility"
    | "lastImported"
    | "eventsTitle"
    | "noEvents"
    | "attachments"
    | "openAttachment"
    | "attachmentMetadataOnly"
    | "attachmentMissing"
    | "attachmentRejected"
    | "dshTitle"
    | "dshUnavailable"
    | "tree"
    | "subagents"
    | "tasks"
    | "todos"
    | "approvals"
    | "jobs"
    | "diffs"
    | "noDshRows"
    | "paired"
    | "unpaired"
    | "tombstone"
    | "revision"
    | "seq"
    | "depth"
    | "importResult"
    | "listed"
    | "imported"
    | "skipped"
    | "failed"
    | "issues"
    | "errorUnavailable"
    | "errorFallback"
    | "formatLabel"
    | "adapterLabel"
    | "completenessLabel"
    | "from"
    | "to";

const MESSAGES: Record<HarnessLocale, Record<HarnessMessageKey, string>> = {
    zh: {
        pageTitle: "导入历史",
        pageSubtitle: "只读浏览其他 harness 的会话；导入内容不会自动进入智能体上下文。",
        refresh: "刷新",
        loading: "正在读取导入历史…",
        loadFailed: "读取导入历史失败。",
        retry: "重试",
        emptyTitle: "还没有导入历史",
        emptyBody: "先检测本机来源，预览会话数量，再导入到一个独立的历史库。",
        detect: "检测来源",
        detecting: "正在检测…",
        preview: "预览",
        previewing: "正在预览…",
        import: "导入",
        importing: "正在导入…",
        importHint: "导入只读取来源，不写入“我的会话”，也不会自动进入上下文。",
        detectHint: "检测与预览不会写入任何历史行。",
        importNeedsSource: "存在多个来源适配器，请先选择来源。",
        chooseSource: "请选择来源",
        noAdapterKnown:
            "尚未发现来源适配器。直接预览会探测本机来源；若配置了多个适配器，请先完成一次探测再选择。",
        detectedOnly: "仅探测",
        sourceKind: "来源 harness",
        allSources: "全部来源",
        project: "项目目录",
        role: "角色",
        filter: "筛选",
        resetFilters: "清空筛选",
        statsSources: "来源",
        statsSessions: "会话",
        statsMetadata: "仅元数据",
        statsUnverified: "未验证",
        sessionsTitle: "导入会话",
        detectionsTitle: "探测与导入结果",
        noSessions: "没有符合筛选条件的导入会话。",
        noDetections: "没有探测记录。",
        advancedView: "高级视图（Postgres 行）",
        hideAdvancedView: "收起高级视图",
        normalizedSchema: "归一化 schema",
        projectionDomain: "投影域",
        detectionConfidence: "检测置信度",
        chunks: "分块",
        eventsShort: "事件",
        attachmentsShort: "附件",
        completeFull: "完整",
        completePartial: "部分",
        completeMetadata: "仅元数据",
        completeUnknown: "未知完整度",
        unverified: "未验证",
        metadataOnly: "仅元数据",
        openSession: "打开会话",
        backToList: "返回列表",
        sessionDetail: "会话详情",
        sourceSession: "来源会话",
        startedAt: "开始时间",
        endedAt: "结束时间",
        cwd: "目录",
        visibility: "可见性",
        lastImported: "最近导入",
        eventsTitle: "事件",
        noEvents: "该会话没有可显示的事件。",
        attachments: "附件",
        openAttachment: "打开附件",
        attachmentMetadataOnly: "仅元数据",
        attachmentMissing: "源已缺失",
        attachmentRejected: "已拒绝",
        dshTitle: "DSH 树与任务投影",
        dshUnavailable: "该会话没有 DSH v4 投影；只显示通用事件流，不伪造树或任务。",
        tree: "会话树",
        subagents: "子智能体",
        tasks: "任务板",
        todos: "TODO 快照",
        approvals: "审批配对",
        jobs: "Job 配对",
        diffs: "工具 diff 引用",
        noDshRows: "没有投影行。",
        paired: "已配对",
        unpaired: "未配对",
        tombstone: "墓碑",
        revision: "revision",
        seq: "seq",
        depth: "depth",
        importResult: "导入结果",
        listed: "列出",
        imported: "导入",
        skipped: "跳过",
        failed: "失败",
        issues: "问题",
        errorUnavailable: "来源适配器不可用或未配置。",
        errorFallback: "操作失败，请重试。",
        formatLabel: "格式",
        adapterLabel: "adapter",
        completenessLabel: "完整度",
        from: "起始时间",
        to: "结束时间",
    },
    en: {
        pageTitle: "Imported history",
        pageSubtitle:
            "Read-only browsing for other harnesses; imported content never enters Agent context automatically.",
        refresh: "Refresh",
        loading: "Loading imported history…",
        loadFailed: "Could not load imported history.",
        retry: "Retry",
        emptyTitle: "No imported history yet",
        emptyBody:
            "Detect a local source, preview the session count, then import it into a separate history library.",
        detect: "Detect source",
        detecting: "Detecting…",
        preview: "Preview",
        previewing: "Previewing…",
        import: "Import",
        importing: "Importing…",
        importHint:
            "Import reads the source only; it never writes My sessions and never enters context automatically.",
        detectHint: "Detection and preview write no history rows.",
        importNeedsSource: "Multiple source adapters are available; choose one first.",
        chooseSource: "Choose a source",
        noAdapterKnown:
            "No source adapter discovered yet. Preview probes local sources; if several adapters are configured, run one probe first and then pick a source.",
        detectedOnly: "detected",
        sourceKind: "Source harness",
        allSources: "All sources",
        project: "Project directory",
        role: "Role",
        filter: "Filter",
        resetFilters: "Clear filters",
        statsSources: "Sources",
        statsSessions: "Sessions",
        statsMetadata: "Metadata only",
        statsUnverified: "Unverified",
        sessionsTitle: "Imported sessions",
        detectionsTitle: "Detection and import results",
        noSessions: "No imported session matches these filters.",
        noDetections: "No detection records.",
        advancedView: "Advanced view (Postgres row)",
        hideAdvancedView: "Hide advanced view",
        normalizedSchema: "Normalized schema",
        projectionDomain: "Projection domain",
        detectionConfidence: "Detection confidence",
        chunks: "Chunks",
        eventsShort: "Events",
        attachmentsShort: "Attachments",
        completeFull: "Full",
        completePartial: "Partial",
        completeMetadata: "Metadata only",
        completeUnknown: "Unknown completeness",
        unverified: "Unverified",
        metadataOnly: "Metadata only",
        openSession: "Open session",
        backToList: "Back to list",
        sessionDetail: "Session detail",
        sourceSession: "Source session",
        startedAt: "Started",
        endedAt: "Ended",
        cwd: "Directory",
        visibility: "Visibility",
        lastImported: "Last imported",
        eventsTitle: "Events",
        noEvents: "This session has no displayable events.",
        attachments: "Attachments",
        openAttachment: "Open attachment",
        attachmentMetadataOnly: "Metadata only",
        attachmentMissing: "Source missing",
        attachmentRejected: "Rejected",
        dshTitle: "DSH tree and task projection",
        dshUnavailable:
            "No DSH v4 projection for this session; only the generic event stream is shown.",
        tree: "Session tree",
        subagents: "Subagents",
        tasks: "Task board",
        todos: "TODO snapshot",
        approvals: "Approval pairs",
        jobs: "Job pairs",
        diffs: "Tool diff refs",
        noDshRows: "No projection rows.",
        paired: "Paired",
        unpaired: "Unpaired",
        tombstone: "Tombstone",
        revision: "revision",
        seq: "seq",
        depth: "depth",
        importResult: "Import result",
        listed: "Listed",
        imported: "Imported",
        skipped: "Skipped",
        failed: "Failed",
        issues: "Issues",
        errorUnavailable: "The source adapter is unavailable or not configured.",
        errorFallback: "The operation failed. Try again.",
        formatLabel: "Format",
        adapterLabel: "adapter",
        completenessLabel: "Completeness",
        from: "From",
        to: "To",
    },
};

export function harnessLabel(locale: string, key: HarnessMessageKey): string {
    return MESSAGES[locale === "en" ? "en" : "zh"][key];
}

export function completenessLabel(locale: string, completeness: string | null | undefined): string {
    switch ((completeness ?? "").toLowerCase()) {
        case "full":
            return harnessLabel(locale, "completeFull");
        case "partial":
            return harnessLabel(locale, "completePartial");
        case "metadata_only":
            return harnessLabel(locale, "completeMetadata");
        default:
            return harnessLabel(locale, "completeUnknown");
    }
}

export function formatVersionLabel(
    formatFamily: string | null | undefined,
    formatVersion: number | null | undefined,
): string {
    const family = formatFamily ?? "format";
    return formatVersion == null ? `${family}:?` : `${family}:v${formatVersion}`;
}

export function formatTimestamp(value: string | null | undefined, locale: string): string {
    if (!value) return "—";
    const parsed = new Date(value);
    if (Number.isNaN(parsed.getTime())) return value;
    return new Intl.DateTimeFormat(locale === "en" ? "en-US" : "zh-Hans", {
        dateStyle: "medium",
        timeStyle: "short",
    }).format(parsed);
}
