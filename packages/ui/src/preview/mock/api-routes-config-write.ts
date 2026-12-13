/**
 * 配置写面：PUT /config/{layer}/{domain}、DELETE workspace-default 单键、meta 与工具分类。
 */
import {
    type MockRouteContext,
    parseEmbeddingProfile,
    entriesFor,
    memoryFor,
    mergedEntries,
    flattenWrite,
} from "./api-server-support";

// 会话/消息/投影夹具（长值样本供聊天面折行取证）。

// team-board 真挂载读数夹具（真栈无写端点 ⇒ 只能在预览车道造非空投影）。

// 工作区智能体夹具 —— capSource 四态 + 记忆/角色绑定 + 写面判定。

// 个人主体列表夹具（行内「配置」入口 + 详情抽屉的唯一数据源）。

// 工作区成员面夹具 + dispatch（没有它成员页报 API error 404）。

// 角色页的原子目录 —— 从 CP policy 源码派生（43 = 40 action + 3 capability），
// 不抄第二份清单；派生与边界见 data/roleCatalog.ts 文件头。

// 工作区**自动化任务**与**仓库状态**两条读面 —— 缺它们时页面是
// 「请求失败」红条 / 文件树面板常驻「加载失败」。夹具与出处见 data/scheduledTasks.ts 文件头。

export function handleConfigWriteRoutes(ctx: MockRouteContext): boolean | void {
    const { path, req, respond, url, log } = ctx;
    // 写路径：真组件保存走 PUT /config/{layer}/{domain}，
    // 这里只按产品契约收下 map 并落内存（不校验、不回 400）。
    // 共享 workspace-default 层：wire 值小写，与契约
    // PUT /config/workspace-default/{domain} 一致。
    const writeMatch = path.match(/^\/config\/(instance|user|workspace-default)\/([a-z0-9-]+)$/);
    if (writeMatch && (req.method ?? "GET") === "PUT") {
        const [, layer, domain] = writeMatch;
        let raw = "";
        req.on("data", (chunk) => {
            raw += String(chunk);
        });
        req.on("end", () => {
            let parsed: Record<string, unknown> = {};
            try {
                parsed = raw ? (JSON.parse(raw) as Record<string, unknown>) : {};
            } catch {
                parsed = {};
            }
            // 平铺体（logging 那种）原样落库；嵌套体（{profile:{…}}）展开成点号键 ——
            // 不展开就会出现「PUT 200 但 GET ?layer 仍是 fixture 值」的假保真。
            const flat = flattenWrite(parsed);
            if (domain === "embedding" && (Object.keys(flat).length === 0 || flat.profile === "")) {
                // 「清除并恢复继承」产品发 {}：必须把本层 profile 的点号键一起清掉，
                // 否则 fixtures 里的点号键还会被解析成残留值。
                flat.profile = "";
                flat["profile.providerId"] = "";
                flat["profile.connectionKey"] = "";
                flat["profile.model"] = "";
            } else if (domain === "embedding" && flat.profile) {
                const profile = parseEmbeddingProfile({ profile: flat.profile });
                if (profile) {
                    flat["profile.providerId"] = profile.providerId;
                    flat["profile.connectionKey"] = profile.connectionKey;
                    flat["profile.model"] = profile.model;
                    flat.model = profile.model;
                }
            }
            Object.assign(memoryFor(layer, domain), flat);
            log?.(`[mock-api] PUT /config/${layer}/${domain} → ${Object.keys(flat).length} 键`);
            return respond(200, {
                domain,
                layer,
                entries: mergedEntries(layer, domain),
            });
        });
        return true;
    }

    // 清掉 workspace-default 层的单个键（回落到 user/instance/code）。
    const wsDefaultDelete = path.match(
        /^\/config\/workspace-default\/([a-z0-9-]+)\/([A-Za-z0-9_.-]+)$/,
    );
    if (wsDefaultDelete && (req.method ?? "GET") === "DELETE") {
        const [, domain, key] = wsDefaultDelete;
        const memory = memoryFor("workspace-default", domain);
        delete memory[key];
        log?.(`[mock-api] DELETE /config/workspace-default/${domain}/${key}`);
        return respond(200, { deleted: true });
    }

    // 配置域：GET /config/{domain}（全量）、带 layer 的 entries、meta。
    const configMatch = path.match(/^\/config\/([a-z0-9-]+)(?:\/meta)?$/);
    if (configMatch) {
        const domain = configMatch[1];
        const isMeta = path.endsWith("/meta");
        if (isMeta) {
            // meta 是产品已登记契约（ConfigKeyMeta）：真组件用 writable/locked
            // 决定渲染可编辑控件还是只读行。空 keys ⇒ 全只读 ⇒ B 轻量版编辑不了，
            // 所以这里按 schema 生成 meta（值本身仍来自 fixtures 层）。
            const layer = url.searchParams.get("layer") ?? "instance";
            const instanceEntries = entriesFor(domain);
            const instanceMemory = memoryFor("instance", domain);
            const userMemory = memoryFor("user", domain);
            const workspaceDefaultMemory = memoryFor("workspace-default", domain);
            /**
             * `source` 必须按实际来源填，两条理由：
             * ① 取值必须 ∈ 契约枚举（openapi:6357 只有 instance|user|workspace-default|workspace|env|default）；
             * ② 恒值 ⇒ 「谁覆盖了这个键」在实例页**永远显示不出来**，是个「看起来正常、其实永远为假」的信号。
             * 现按契约逐字（openapi:6357「Resolved provenance of the value」）给**解析后的来源**，
             * 优先级与产品自述的层序一致：workspace-default > user > instance > default（mock 无 env overlay）。
             * 键集合取三层并集：只在 user 层存在的覆盖键也要出现，否则「被覆盖」这件事在实例页没有落点。
             */
            const resolvedSource = (key: string): string => {
                if (Object.prototype.hasOwnProperty.call(workspaceDefaultMemory, key)) {
                    return "workspace-default";
                }
                if (Object.prototype.hasOwnProperty.call(userMemory, key)) return "user";
                if (Object.prototype.hasOwnProperty.call(instanceMemory, key)) return "instance";
                if (Object.prototype.hasOwnProperty.call(instanceEntries, key)) return "instance";
                return "default";
            };
            const allKeys = Array.from(
                new Set([
                    ...Object.keys(instanceEntries),
                    ...Object.keys(instanceMemory),
                    ...Object.keys(userMemory),
                    ...Object.keys(workspaceDefaultMemory),
                ]),
            );
            const keys = allKeys.map((key) => ({
                key,
                source: resolvedSource(key),
                locked: false,
                writable: true,
                reason: null,
                instanceEligible: true,
                defaultPresent: true,
                overridable: true,
                // 契约 required（openapi:6354）里还有 adminLocked —— 原实现整个字段都缺。
                adminLocked: false,
                lockReason: null,
            }));
            const overriddenCount = keys.filter(
                (item) => item.source === "user" || item.source === "workspace-default",
            ).length;
            log?.(
                `[mock-api] GET /config/${domain}/meta?layer=${layer} → ${keys.length} 键，其中 ${overriddenCount} 键被上层覆盖`,
            );
            return respond(200, { keys });
        }
        const layer = url.searchParams.get("layer");
        if (layer) {
            return respond(200, {
                domain,
                layer,
                entries: mergedEntries(layer, domain),
                envOverridden: {},
            });
        }
        return respond(200, mergedEntries("instance", domain));
    }

    // approval-policy 域「工具分类」页签（ToolFacesView）需要的唯一 mock
    // 端点。响应按 PolicyToolFaceView 的数组形状返回空目录 ——
    // mock lane 没有真实工具注册表，空数组即「暂无工具记录」，不虚构分类行。
    if (path === "/policy/tool-faces" && (req.method ?? "GET") === "GET") {
        return respond(200, []);
    }

    return;
}
