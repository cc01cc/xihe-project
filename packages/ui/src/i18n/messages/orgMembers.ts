/**
 * task-1481 i18n 约定：设置 / 资源 / 成员页的描述性文案（如页头 `desc`）≤ 30 字。
 * 超限说明它把多件事塞进了一句：操作解释降到 tooltip，纯重复内容删除。
 * 本卡先以注释约束，后续可接门脚本。
 */
export const messages = {
    "zh-CN": {
        orgMembers: {
            // PLAN-0773 M3（task-240）：全局模块「组织成员」读面。404 与 403 是**两个语义**：
            // 404 ORG_UNIT_NOT_FOUND = 非成员/不存在（不许说「没权限」）；403 FORBIDDEN = 缺
            // READ_ORG_UNIT_MEMBERS 原子（权限问题，明写「不是功能没提供」）。写面按钮全禁用。
            // task-509 补提交：403 卡**仍点名缺失原子**（`OrgMembersView.spec.ts` 与
            // `packages/ui/AGENTS.md` 的 atom-denied 口径都要求点名），只把内部术语换成用户话。
            title: "组织成员",
            // task-1481：只回答「这是什么」；操作说明留在控件附近，不再塞进副标题。
            desc: "按单元查看成员与可见智能体。",
            searchPlaceholder: "在可见组织树内搜索名称…",
            searchEmpty: "没有命中的组织单元。",
            treeEmpty: "当前账号不在任何组织单元中，或组织树为空。",
            treeLoading: "正在加载组织树…",
            treeError: "组织树加载失败",
            retry: "重试",
            notFoundTitle: "无法查看组织单元",
            notFoundDesc: "该组织单元不存在，或当前账号不是任何单元的成员。",
            atomDeniedTitle: "缺少读取权限",
            atomDeniedDesc:
                "当前身份缺少 READ_ORG_UNIT_MEMBERS 权限原子；这是授权问题，不是功能没提供。",
            membersTitle: "单元成员",
            includeDescendants: "含子单元成员",
            /**
             * task-1481：开关 tooltip 同时说明「层级范围」与「可见智能体」两件事。
             * 保持一句话，不把成员目录的实现细节搬到页面上。
             */
            includeDescendantsTitle: "含所有下级单元；成员表也列出可见智能体。",
            colName: "名称",
            colKind: "类型",
            colUnit: "所在单元",
            colRole: "角色",
            colOwnership: "归属",
            colActions: "操作",
            filterSearch: "筛选",
            filterSearchPlaceholder: "按名称或成员标识搜索…",
            filterAll: "全部",
            filterOwnershipUser: "用户",
            filterOwnershipInstance: "实例",
            filterOwnershipNone: "未知",
            filterClear: "清除筛选",
            filterNoMatch: "没有匹配当前筛选的成员。",
            batchSelected: "已选 {count} 项",
            batchSelectAll: "全选当前结果",
            batchSelectOne: "选择 {name}",
            batchMove: "移动到单元",
            batchRemove: "移出单元",
            batchRole: "改角色",
            batchAlreadyInUnit: "已在该单元，未移动。",
            batchNoUnit: "该成员不在任何单元，无法移出。",
            batchAgentRole: "智能体角色在工作区管理，不能在这里批量改。",
            batchRoleGated: "缺少 MANAGE_ROLES 权限，无法改角色。",
            batchMoveTitle: "批量移动到单元",
            batchMoveDesc: "把选中的成员移动到目标单元；成功项不会因其他项失败而回滚。",
            batchMoveTarget: "选择目标单元",
            batchMoveLoading: "正在读取单元列表…",
            batchMoveLoadFailed: "单元列表读取失败，无法选择目标。",
            batchMoveHint: "移动会改变成员归属；如果会影响其名下工作区，服务端会在写入时确认。",
            batchMoveConfirm: "确认移动",
            batchRemoveTitle: "批量移出成员",
            batchRemoveDesc:
                "把选中的 {count} 名成员从各自当前单元移出；账号与角色绑定不变。成功项不回滚。",
            batchRemoveConfirm: "确认移出",
            batchRoleTitle: "批量修改角色",
            batchRoleDesc: "用所选角色替换每个成员的实例级角色绑定；保留其他人的绑定。",
            batchRoleConfirm: "确认修改",
            batchResultSummary: "成功 {ok} · 失败 {failed}",
            batchResultSuccess: "成功",
            batchResultFailure: "失败：{detail}",
            batchResultClear: "清除结果",
            guardPermissionsLoading: "正在读取权限…",
            guardPermissionsUnread: "权限读取失败，写操作暂时关闭；稍后重试。",
            guardManageMembers: "缺少 MANAGE_ORG_UNIT_MEMBERS 权限，不能移动或移出成员。",
            guardManageRoles: "缺少 MANAGE_ROLES 权限，不能修改角色。",
            guardSelf: "当前账号不能修改自己；请由另一名有权限的管理员操作。",
            guardSuperUnknown: "无法确认该成员是否超级管理员，已禁止移出。",
            guardSuperAdmin: "超级管理员不可移出。",
            rowMoveAction: "移动到单元",
            rowMoveTitle: "移动成员",
            rowMoveDesc: "把 {name} 移动到目标单元。",
            currentUnit: "当前单元：{name}",
            ownershipUser: "用户账号",
            ownershipUserAgent: "用户归属",
            ownershipInstance: "实例归属",
            unitOutsideView: "不在当前单元",
            directoryPartial: "部分智能体目录未读取成功：{detail}",
            roleLoading: "正在读取角色…",
            roleGated: "需实例管理员",
            roleUnread: "角色读取失败",
            roleNone: "无角色",
            roleAgentScoped: "工作区范围",
            roleEdit: "编辑角色",
            rolePopoverTitle: "分配实例访问角色",
            rolePopoverHint: "保存会全量替换该成员的实例角色绑定，并保留其他人的绑定。",
            roleNoneAvailable: "没有可分配的角色。",
            roleSave: "保存角色",
            actionsDetail: "详情",
            actionsRemove: "移出",
            // task-1481：操作列只留详情与 ⋯；⋯ 的无障碍名必须点名成员。
            actionsMoreFor: "{name}的更多操作",
            inlineCreate: "＋ 新建成员",
            inlineAttach: "＋ 添加已有成员",
            addInlineHint: "新建会创建账号或智能体；添加已有成员只把未归属主体放进当前单元。",
            createIntoUnit: "创建后放进：{name}",
            createPendingPlace: "主体已创建，但还没加入当前单元；重试只会重发加入，不会重复建号。",
            createRetryPlace: "重试加入",
            attachTitle: "添加已有成员",
            attachIntoUnit: "加入：{name}",
            kindHuman: "人类",
            kindAgent: "智能体",
            superAdminBadge: "实例超管",
            selectUnit: "在左栏选择一个组织单元，查看它的成员。",
            expand: "展开下级",
            collapse: "收起下级",
            membersEmpty: "该单元没有成员。",
            membersLoading: "正在加载成员…",
            membersError: "成员列表加载失败",
            writeNewUnit: "新建子单元",
            writeRename: "改名",
            writeMove: "搬移",
            writeAddMember: "加成员",
            writeRemoveMember: "移成员",
            writeChangeRole: "改角色",
            // task-44（D-1440 / A 方案）：智能体的权限 / 技能 / 记忆都在工作区里管理 ⇒ 本页只做深链。
            // 文案纪律（Lead 2026-11-15 裁定）：**不写实现事实** —— 不出现 409、原子名、端点名、
            // 「工作区行 vs 实例行」这类我们内部怎么存的说法；用户要知道的只是"这件事在工作区里做"。
            agentOpenTitle: "在目标工作区打开",
            agentOpenDesc:
                "这个智能体的权限、技能与记忆都在具体工作区里管理；本页只负责把你送到那个工作区，不在这里重复实现。",
            agentOpenPickerLabel: "目标工作区",
            agentOpenButton: "打开智能体面板",
            agentOpenLoading: "正在读取你可以访问的工作区…",
            agentOpenError: "读取工作区列表失败，无法确定打开位置。",
            agentOpenEmpty: "你在任何工作区里都不是成员，暂时没有可打开的位置。",
            agentOpenHint:
                "落地后会自动展开这个智能体；在该工作区没有管理权限时，面板只给只读视图。",
            agentOpenCost: "跳转只是去那个工作区细看；绑定可以直接在下面的选择器里做。",
            agentBindTitle: "绑定到工作区",
            agentBindDesc:
                "勾选工作区再提交：智能体在这些工作区获得基础权限，保存后显示它实际能做什么。",
            agentBindSubmit: "绑定所选工作区",
            agentBindCapSummary: "当前生效：{count} 个原子 · {source}",
            detailTitle: "成员详情",
            detailDesc: "只读视图：工作区成员角色、访问角色绑定、权限可得性与所属单元。",
            detailKindLabel: "类型",
            detailIdLabel: "成员标识",
            detailUnitLabel: "所属单元",
            detailUnitCost: "只显示成员直接挂载的单元，不推算到根的完整链路。",
            detailWorkspaceRoleTitle: "工作区成员角色",
            detailWorkspaceRoleDesc: "逐个查你可见的工作区；这不是「他属于哪些工作区」的全集。",
            detailWorkspaceRoleLoad: "查询工作区角色",
            detailWorkspaceRoleLoading: "正在查询工作区角色…",
            detailWorkspaceRoleCap: "已查 {checked} 个可见工作区（上限 {cap}）。",
            detailWorkspaceRoleEmpty: "在你可见的工作区里没查到该成员的角色。",
            detailWorkspaceRoleError: "工作区清单读取失败，未能查询。",
            detailWorkspaceRoleDenied: "无权查看",
            detailWorkspaceRoleAgent:
                "智能体不是工作区成员，它的工作区绑定在「工作区 → 智能体」里管理。",
            detailWorkspaceRoleEditHint: "改角色在对应工作区的成员页进行；本页只读。",
            detailAccessRoleTitle: "访问角色绑定（实例级）",
            detailAccessRoleDesc: "与上面的工作区成员角色是两条不同的轴，不合并显示。",
            detailAccessRolePending: "正在读取权限投影…",
            detailAccessRoleUnread: "权限投影读取失败；这不等于没有权限，稍后重试。",
            detailAccessRoleGated: "需实例管理员：本段要求 MANAGE_ROLES 权限原子，当前身份没有。",
            detailAccessRoleLoading: "正在读取访问角色绑定…",
            detailAccessRoleEmpty: "该成员没有实例级访问角色绑定。",
            detailAccessRoleError: "访问角色绑定读取失败。",
            detailAccessRoleAgent:
                "智能体的访问角色是工作区范围：请用上方的「绑定到工作区」；实例级绑定对它不适用。",
            detailAccessRoleWritable:
                "直授原子面已刻意退役（410），能力改由访问角色绑定授予；保存会全量替换实例范围，但会保留其他人的绑定。",
            detailAccessRoleSave: "保存绑定",
            detailAtomsTitle: "权限原子",
            detailAtomsSourceHint: "原子由服务端按当前工作区计算，本页不根据角色或绑定推断。",
            detailAtomsWorkspacePlaceholder: "选择要以哪个工作区求值",
            detailAtomsLoad: "读取该成员的权限",
            detailAtomsLoading: "正在读取该成员的权限…",
            detailAtomsDeniedTitle: "无权读取",
            detailAtomsDeniedDesc:
                "服务端对该成员与你的组合返回 404（与「不存在」同形，不泄露存在性）⇒ 这不代表该成员没有权限。",
            detailAtomsError: "权限读取失败",
            detailAtomsWorkspaceError: "读取工作区列表失败，无法确定求值范围。",
            detailAtomsInstanceTitle: "实例级",
            detailAtomsWorkspaceTitle: "工作区范围（{name}）",
            detailAtomsAtomCount: "{count} 个原子",
            detailAtomsEmpty: "该范围没有有效原子。",
            detailActionsTitle: "可执行动作",
            detailActionChangeRole: "改角色",
            detailActionRemove: "移除成员",
            detailActionsBatchReason:
                "这里的两个按钮与成员表行内的操作是同一套写面；移除会先要求确认。",
            detailActionsAdminReason: "改角色与移除都需要相应管理权限；实例管理员覆盖全部工作区。",
            // task-136（J1/J2/J3）：写面接真实契约后的文案。服务端原文刻意不改写 ——
            // code/detail/requestId 由组件原样渲染，这里只提供标签。键名不出现在模板注释里（test-utils 裸键护栏）。
            writeHint:
                "在这里新建或改名单元，或添加、移动、移出成员、修改角色。每次保存成功后，页面都会自动刷新为最新结果。",
            writeNeedsSelection: "先在左栏选择一个组织单元。",
            writeNeedsSelectionHint:
                "先选择一个单元，才能新建子单元 / 改名 / 加成员 / 移成员 / 改角色。",
            writeCancel: "取消",
            writeSubmit: "提交",
            writeBusy: "提交中…",
            writeOk: "已保存，页面已刷新。",
            writeNameLabel: "名称",
            writeParentLabel: "父单元",
            writeParentTop: "（顶层单元，没有父单元）",
            writeParentScan:
                "父单元候选只包含左栏树里已经加载过的单元；要找的单元不在列表里，先展开它的上级。",
            writeNewUnitDesc:
                "新单元挂在当前选中的单元下面。同一父单元下不能重名 —— 重名由服务端拒绝，界面不预判。",
            writeRenameDesc: "只改名称，不动成员与下级单元。",
            writeMoveDesc: "搬移会改整个子树的归属。环与越权都交给服务端判定，界面不做本地预检。",
            writeMemberKindLabel: "成员类型",
            writeSubjectLabel: "成员",
            writeSubjectSearch: "按用户名或邮箱搜索",
            writeSubjectSearching: "正在搜索…",
            writeSubjectEmpty: "没有匹配的成员。",
            writeSubjectAgents: "可选的智能体来自当前可见的主体；看不到的不在这里。",
            writeSubjectPick: "请选择一个成员。",
            writeAddMemberDesc:
                "成员会被放到当前选中的单元。服务端算出受影响的工作区后，需要你确认才会真正写入。",
            writeRemoveDesc:
                "把成员从这个单元移出（成员本身不会被删除）。这一步没有反向接口，不可撤销。",
            writeConfirmMoveTitle: "这次移动会影响该成员名下的工作区",
            writeConfirmCount: "服务端原文里的数量：{count} 个工作区",
            writeConfirmCountUnknown: "服务端没有在原文里给出数量。",
            writeConfirmDetailLabel: "服务端原文",
            writeConfirmDerivedTitle: "本地能看到的 OWNER 工作区",
            writeConfirmDerivedPartial:
                "可能不全：服务端把你看不见的工作区也算进去了，这里只列出当前账号可见的那部分。",
            writeConfirmDerivedNone:
                "本地无法列出完整清单：被移动的不是你本人，目前也无法按成员反查其名下的工作区。",
            writeConfirmDerivedEmpty: "在你可见的工作区里，该成员没有任何 OWNER 工作区。",
            writeConfirmSelf:
                "被移动的就是你自己：移出后你会立刻失去这个子树的查看权限；再想搬回原单元会被拒绝（该单元不在你的管理范围内）。",
            writeConfirmMove: "确认移动",
            writeConfirmRemoveTitle: "确认把该成员移出这个单元？",
            writeConfirmRemoveSelf:
                "被移除的是你自己：移除后你会立刻失去这个子树的查看权限，而且目前无法自行恢复。",
            writeConfirmRemove: "确认移出",
            writeConfirmRemoveOther: "移出只影响这个单元的成员列表，不动成员本身的账号或角色绑定。",
            writeProblemTitle: "服务端拒绝了这次写入（原文）",
            writeProblemStatus: "HTTP",
            writeProblemCode: "code",
            writeProblemDetail: "detail",
            writeProblemRequest: "requestId",
            writeProblemNoCode: "服务端没有返回错误码（可能是网络问题或未知错误）。",
            writeRolesBaselineUnknown: "目前无法读取这个单元已绑定的角色，所以这里不显示角色列表。",
            writeRolesBaselineHint:
                "角色写入是整集覆盖：先以空集建立基线，再逐条加上；直接提交会静默清掉既有绑定。",
            writeRolesEstablish: "以空集建立基线",
            writeRolesBaseline: "本地基线：{count} 个角色",
            writeRolesEmpty:
                "角色目录里没有命中治理白名单的角色（服务端只接受 MANAGE_ORG_UNITS / MANAGE_ORG_UNIT_MEMBERS / READ_ORG_UNIT_MEMBERS 三个原子）。这是环境限制，不等于没有权限。",
            writeRolesAdd: "加上",
            writeRolesUnbind: "解绑",
            writeRolesNoCandidates: "没有可加的角色。",
            writeRolesMirror: "白名单是服务端规则的映射副本，判定仍在服务端；越界会原样返回 409。",
            writeRolesNotConfirmed: "基线未知：先按上面说的建立基线，再改角色。",
            // task-1400 M5（用户 2026-11-28 裁定）：表内「＋」→ 一个对话框、同一个表单，
            // 类型是表单字段；人类账号的一次性临时密码只在页内展示一次，不发邮件。
            createEntry: "＋ 新建成员",
            createTitle: "新建成员",
            createDesc:
                "在当前选中单元里直接建一个新成员：先选类型，再填该类型的字段，一个按钮提交。",
            createKindLabel: "类型",
            createEmailLabel: "邮箱",
            createEmailRequired: "请填写邮箱（新建账号的唯一必填项）。",
            createEmailInvalid: "邮箱格式不正确，例：name{'@'}example.com。",
            createUsernameLabel: "用户名（可选）",
            createUsernameHint:
                "留空则由服务端按邮箱生成；填写时只能用字母 / 汉字 / 数字，且不能以数字开头。",
            createNameLabel: "显示名（可选）",
            createAgentNameLabel: "智能体名称",
            createAgentNameHint: "字母 / 汉字 / 数字，且不能以数字开头；创建后放进当前单元。",
            createTemplateLabel: "模板（可选）",
            createTemplateDefault: "不使用模板",
            createTemplateHint: "模板提供默认配置；下面的模型意图会覆盖模板里的模型。",
            createTemplateLoading: "正在读取可用模板…",
            createTemplateUnavailable: "模板列表读取失败；仍可按名称创建。",
            createTemplateEmpty: "没有可用模板；仍可按名称创建。",
            createModelUnavailable:
                "没有可用的模型连接或模型目录；可先只填名称创建，稍后在智能体详情里配置模型。",
            createSubmit: "创建并加入",
            createNeedsUnit: "先在左栏选中一个组织单元，才能建成员。",
            createPasswordDesc: "账号 {account} 已创建并加入当前单元。一次性临时密码如下：",
            createPasswordOnce: "这段密码只显示这一次：关闭后无法再次查看，请现在复制并转交本人。",
            createCopy: "复制",
            createCopied: "已复制",
            createDone: "我已保存，关闭",
        },
    },
    "en-US": {
        orgMembers: {
            title: "Org members",
            // task-1481: name the page only; operational details belong next to the controls.
            desc: "Members and agents by unit.",
            searchPlaceholder: "Search names in the visible tree…",
            searchEmpty: "No org unit matched.",
            treeEmpty: "This account belongs to no org unit, or the tree is empty.",
            treeLoading: "Loading org tree…",
            treeError: "Failed to load the org tree",
            retry: "Retry",
            notFoundTitle: "Org unit unavailable",
            notFoundDesc: "The unit does not exist, or this account is not a member of any unit.",
            atomDeniedTitle: "Missing read permission",
            atomDeniedDesc:
                "This identity lacks the READ_ORG_UNIT_MEMBERS permission atom — a permission issue, not a missing feature.",
            membersTitle: "Unit members",
            includeDescendants: "Include sub-unit members",
            includeDescendantsTitle:
                "Include all nested units; the table also lists visible agents.",
            colName: "Name",
            colKind: "Type",
            colUnit: "Unit",
            colRole: "Role",
            colOwnership: "Ownership",
            colActions: "Actions",
            filterSearch: "Filter",
            filterSearchPlaceholder: "Search by name or member ID…",
            filterAll: "All",
            filterOwnershipUser: "User",
            filterOwnershipInstance: "Instance",
            filterOwnershipNone: "Unknown",
            filterClear: "Clear filters",
            filterNoMatch: "No members match the current filters.",
            batchSelected: "{count} selected",
            batchSelectAll: "Select all current results",
            batchSelectOne: "Select {name}",
            batchMove: "Move to unit",
            batchRemove: "Remove from unit",
            batchRole: "Change role",
            batchAlreadyInUnit: "Already in this unit; not moved.",
            batchNoUnit: "This member is not in any unit, so it cannot be removed.",
            batchAgentRole:
                "Agent roles are managed in the workspace and cannot be changed in bulk here.",
            batchRoleGated: "Missing MANAGE_ROLES permission; role changes are unavailable.",
            batchMoveTitle: "Move members to a unit",
            batchMoveDesc:
                "Move the selected members to the target unit. Successful rows do not roll back if another row fails.",
            batchMoveTarget: "Choose a target unit",
            batchMoveLoading: "Loading units…",
            batchMoveLoadFailed: "Could not load units; no target can be chosen.",
            batchMoveHint:
                "Moving changes membership. If a member owns workspaces, the server will confirm during the write.",
            batchMoveConfirm: "Confirm move",
            batchRemoveTitle: "Remove members from their units",
            batchRemoveDesc:
                "Remove the selected {count} members from their current units. Accounts and role bindings are unchanged. Successful rows do not roll back.",
            batchRemoveConfirm: "Confirm removal",
            batchRoleTitle: "Change roles in bulk",
            batchRoleDesc:
                "Replace each member's instance-level role bindings with the chosen role; other subjects' bindings are kept.",
            batchRoleConfirm: "Confirm change",
            batchResultSummary: "Succeeded {ok} · Failed {failed}",
            batchResultSuccess: "Succeeded",
            batchResultFailure: "Failed: {detail}",
            batchResultClear: "Clear results",
            guardPermissionsLoading: "Loading permissions…",
            guardPermissionsUnread:
                "Could not read permissions; write actions are temporarily unavailable. Try again later.",
            guardManageMembers:
                "Missing MANAGE_ORG_UNIT_MEMBERS permission; members cannot be moved or removed.",
            guardManageRoles: "Missing MANAGE_ROLES permission; roles cannot be changed.",
            guardSelf:
                "You cannot modify your own account here; ask another administrator with permission to do it.",
            guardSuperUnknown:
                "Cannot confirm whether this member is a super administrator, so removal is blocked.",
            guardSuperAdmin: "A super administrator cannot be removed.",
            rowMoveAction: "Move to unit",
            rowMoveTitle: "Move member",
            rowMoveDesc: "Move {name} to the target unit.",
            currentUnit: "Current unit: {name}",
            ownershipUser: "User account",
            ownershipUserAgent: "User-owned",
            ownershipInstance: "Instance-owned",
            unitOutsideView: "Outside current unit",
            directoryPartial: "Part of the agent directory could not be read: {detail}",
            roleLoading: "Reading roles…",
            roleGated: "Instance administrator required",
            roleUnread: "Could not read roles",
            roleNone: "No role",
            roleAgentScoped: "Workspace scope",
            roleEdit: "Edit roles",
            rolePopoverTitle: "Assign instance access roles",
            rolePopoverHint:
                "Saving replaces this member's instance role bindings wholesale and keeps other subjects' bindings.",
            roleNoneAvailable: "No role available to assign.",
            roleSave: "Save roles",
            actionsDetail: "Details",
            actionsRemove: "Remove",
            actionsMoreFor: "More actions for {name}",
            inlineCreate: "+ New member",
            inlineAttach: "+ Attach existing",
            addInlineHint:
                "New creates an account or agent; attach only places an unassigned subject into the current unit.",
            createIntoUnit: "Created into: {name}",
            createPendingPlace:
                "The subject was created but is not in this unit yet; retry only re-sends the placement, not the account creation.",
            createRetryPlace: "Retry placement",
            attachTitle: "Attach existing member",
            attachIntoUnit: "Add to: {name}",
            kindHuman: "Human",
            kindAgent: "Agent",
            superAdminBadge: "Instance super admin",
            selectUnit: "Select an org unit in the left column to see its members.",
            expand: "Expand sub-units",
            collapse: "Collapse sub-units",
            membersEmpty: "No members in this unit.",
            membersLoading: "Loading members…",
            membersError: "Failed to load members",
            writeNewUnit: "New sub-unit",
            writeRename: "Rename",
            writeMove: "Move",
            writeAddMember: "Add member",
            writeRemoveMember: "Remove member",
            writeChangeRole: "Change role",
            // task-44 (D-1440 / option A): an agent's permissions, skills and memory are managed
            // inside a workspace, so this page only deep-links. Same copy discipline as zh: no
            // error codes, atom names or endpoints — the user only needs "this happens in a workspace".
            agentOpenTitle: "Open in a workspace",
            agentOpenDesc:
                "This agent's permissions, skills and memory are all managed inside a specific workspace; this page only takes you there and does not duplicate them.",
            agentOpenPickerLabel: "Target workspace",
            agentOpenButton: "Open agent panel",
            agentOpenLoading: "Reading the workspaces you can access…",
            agentOpenError: "Could not list workspaces, so the target cannot be determined.",
            agentOpenEmpty:
                "You are not a member of any workspace, so there is nothing to open yet.",
            agentOpenHint:
                "The panel opens with this agent expanded; without management rights there it stays read-only.",
            agentOpenCost:
                "Jumping over is only for a closer look; you can bind right in the selector below.",
            agentBindTitle: "Bind to workspaces",
            agentBindDesc:
                "Tick workspaces and submit: the agent gains its starting permissions there, and you see what it can actually do once saved.",
            agentBindSubmit: "Bind selected workspaces",
            agentBindCapSummary: "In effect: {count} atoms · {source}",
            detailTitle: "Member detail",
            detailDesc:
                "Read-only: workspace member role, access-role bindings, permission visibility and org unit.",
            detailKindLabel: "Kind",
            detailIdLabel: "Member id",
            detailUnitLabel: "Org unit",
            detailUnitCost:
                "Shows only the unit the member is attached to, not the full chain to the root.",
            detailWorkspaceRoleTitle: "Workspace member role",
            detailWorkspaceRoleDesc:
                "Probes the workspaces you can see; this is not the full set of workspaces the member belongs to.",
            detailWorkspaceRoleLoad: "Probe workspace roles",
            detailWorkspaceRoleLoading: "Probing workspace roles…",
            detailWorkspaceRoleCap: "Probed {checked} visible workspace(s) (cap {cap}).",
            detailWorkspaceRoleEmpty:
                "No role found for this member in the workspaces you can see.",
            detailWorkspaceRoleError: "Could not read the workspace list, so nothing was probed.",
            detailWorkspaceRoleDenied: "Not permitted",
            detailWorkspaceRoleAgent:
                "An agent principal is not a workspace member; its workspace binding is managed under Workspace → Agents.",
            detailWorkspaceRoleEditHint:
                "Change the role on that workspace's members page; this sheet is read-only.",
            detailAccessRoleTitle: "Access-role bindings (instance scope)",
            detailAccessRoleDesc:
                "A different axis from the workspace member role above; the two are never merged.",
            detailAccessRolePending: "Reading the permission projection…",
            detailAccessRoleUnread:
                "Could not read the permission projection; that is not the same as having no permission. Retry later.",
            detailAccessRoleGated:
                "Requires an instance administrator: this section needs the MANAGE_ROLES permission atom, which this identity lacks.",
            detailAccessRoleLoading: "Reading access-role bindings…",
            detailAccessRoleEmpty: "This member has no instance-scope access-role binding.",
            detailAccessRoleError: "Could not read access-role bindings.",
            detailAccessRoleAgent:
                "An agent's access roles are workspace-scoped: use “Bind to workspaces” above; instance-scope bindings do not apply to it.",
            detailAccessRoleWritable:
                "Direct atom grants are deliberately retired (410); capabilities come from access-role bindings. Saving replaces the instance scope wholesale but keeps other subjects' bindings.",
            detailAccessRoleSave: "Save bindings",
            detailAtomsTitle: "Permission atoms",
            detailAtomsSourceHint:
                "Atoms are computed by the server for the selected workspace; this page never infers them from roles or bindings.",
            detailAtomsWorkspacePlaceholder: "Pick the workspace to evaluate in",
            detailAtomsLoad: "Read this member's permissions",
            detailAtomsLoading: "Reading this member's permissions…",
            detailAtomsDeniedTitle: "Not allowed to read",
            detailAtomsDeniedDesc:
                "The server answers 404 for this member/you pair (identical to “does not exist”, so existence never leaks) — this does not mean the member has no permissions.",
            detailAtomsError: "Could not read permissions",
            detailAtomsWorkspaceError:
                "Could not list workspaces, so the evaluation scope is unknown.",
            detailAtomsInstanceTitle: "Instance scope",
            detailAtomsWorkspaceTitle: "Workspace scope ({name})",
            detailAtomsAtomCount: "{count} atoms",
            detailAtomsEmpty: "No effective atoms in this scope.",
            detailActionsTitle: "Available actions",
            detailActionChangeRole: "Change role",
            detailActionRemove: "Remove member",
            detailActionsBatchReason:
                "These two buttons use the same write surface as the inline member-row actions; removal asks for confirmation first.",
            detailActionsAdminReason:
                "Changing roles and removal both need management rights; an instance administrator covers every workspace.",
            // task-136 (J1/J2/J3): copy for the write surface. The server raw text is never rewritten —
            // code/detail/requestId are rendered verbatim by the component; these are labels only.
            writeHint:
                "Create or rename units, add, move or remove members, change roles. After every successful save the page refreshes to the latest result.",
            writeNeedsSelection: "Select an org unit in the left column first.",
            writeNeedsSelectionHint:
                "Select a unit first to create sub-units, rename, add or remove members, or change roles.",
            writeCancel: "Cancel",
            writeSubmit: "Submit",
            writeBusy: "Submitting…",
            writeOk: "Saved; the page has been refreshed.",
            writeNameLabel: "Name",
            writeParentLabel: "Parent unit",
            writeParentTop: "(top level, no parent)",
            writeParentScan:
                "Parent candidates are limited to units already loaded in the left tree; expand a unit to make its children available.",
            writeNewUnitDesc:
                "The new unit goes under the selected unit. Sibling names must be unique — the server rejects duplicates, the UI does not pre-judge.",
            writeRenameDesc: "Renames only; members and sub-units are untouched.",
            writeMoveDesc:
                "A move rewrites the ownership of the whole subtree. Cycles and scope violations are decided by the server, not pre-checked here.",
            writeMemberKindLabel: "Member kind",
            writeSubjectLabel: "Member",
            writeSubjectSearch: "Search by username or email",
            writeSubjectSearching: "Searching…",
            writeSubjectEmpty: "No matching member.",
            writeSubjectAgents:
                "Agents come from the subjects you can currently see; invisible ones are not here.",
            writeSubjectPick: "Pick a member.",
            writeAddMemberDesc:
                "The member is placed into the selected unit. Nothing is written until you confirm the affected workspaces the server reports.",
            writeRemoveDesc:
                "Removes the member from this unit (the member itself is not deleted). There is no inverse endpoint, so this cannot be undone.",
            writeConfirmMoveTitle: "This move affects workspaces owned by the member",
            writeConfirmCount: "Count from the server raw text: {count} workspace(s)",
            writeConfirmCountUnknown: "The server did not state a count.",
            writeConfirmDetailLabel: "Server raw text",
            writeConfirmDerivedTitle: "OWNER workspaces visible locally",
            writeConfirmDerivedPartial:
                "May be incomplete: the server also counts workspaces you cannot see; only the part visible to this account is listed.",
            writeConfirmDerivedNone:
                "A full list isn't available here: the subject is not you, and workspaces cannot be looked up by member yet.",
            writeConfirmDerivedEmpty:
                "Among the workspaces you can see, this member owns no workspaces.",
            writeConfirmSelf:
                "The subject is you: after the move you immediately lose access to this subtree, and moving yourself back will be refused because the unit is outside your management scope.",
            writeConfirmMove: "Confirm move",
            writeConfirmRemoveTitle: "Remove this member from the unit?",
            writeConfirmRemoveSelf:
                "The subject is you: after removal you immediately lose access to this subtree, and you cannot restore it yourself.",
            writeConfirmRemove: "Confirm removal",
            writeConfirmRemoveOther:
                "Removal only changes this unit's member list; the member's account and role bindings are untouched.",
            writeProblemTitle: "The server rejected this write (raw text)",
            writeProblemStatus: "HTTP",
            writeProblemCode: "code",
            writeProblemDetail: "detail",
            writeProblemRequest: "requestId",
            writeProblemNoCode:
                "The server returned no error code (possibly a network problem or an unknown error).",
            writeRolesBaselineUnknown:
                "The roles bound to this unit cannot be read right now, so no role list is shown here.",
            writeRolesBaselineHint:
                "Role writes replace the whole set: establish an empty baseline first, then add one by one; submitting directly silently clears existing bindings.",
            writeRolesEstablish: "Establish empty baseline",
            writeRolesBaseline: "Local baseline: {count} role(s)",
            writeRolesEmpty:
                "No role in the catalog hits the governance whitelist (the server only accepts MANAGE_ORG_UNITS / MANAGE_ORG_UNIT_MEMBERS / READ_ORG_UNIT_MEMBERS). That is an environment limit, not a permission denial.",
            writeRolesAdd: "Add",
            writeRolesUnbind: "Unbind",
            writeRolesNoCandidates: "No role left to add.",
            writeRolesMirror:
                "The whitelist mirrors the server rule; the decision stays server-side and out-of-scope roles still return 409.",
            writeRolesNotConfirmed:
                "Baseline unknown: establish the baseline above before changing roles.",
            createEntry: "+ New member",
            createTitle: "New member",
            createDesc:
                "Create a member directly in the selected unit: pick a kind, fill that kind's fields, submit with one button.",
            createKindLabel: "Kind",
            createEmailLabel: "Email",
            createEmailRequired:
                "Email is required — it is the only mandatory field for a new account.",
            createEmailInvalid: "Enter a valid email, e.g. name{'@'}example.com.",
            createUsernameLabel: "Username (optional)",
            createUsernameHint:
                "Leave blank to let the server derive it from the email; otherwise letters / Chinese characters / digits, not starting with a digit.",
            createNameLabel: "Display name (optional)",
            createAgentNameLabel: "Agent name",
            createAgentNameHint:
                "Letters / Chinese characters / digits, not starting with a digit; the agent is placed in the selected unit.",
            createTemplateLabel: "Template (optional)",
            createTemplateDefault: "No template",
            createTemplateHint:
                "The template supplies defaults; the model intent below overrides the template's model.",
            createTemplateLoading: "Reading available templates…",
            createTemplateUnavailable: "Could not read templates; you can still create by name.",
            createTemplateEmpty: "No template available; you can still create by name.",
            createModelUnavailable:
                "No usable model connection or model catalog; you can create by name first and configure the model later in the agent detail.",
            createSubmit: "Create and add",
            createNeedsUnit: "Select an org unit in the left column before creating a member.",
            createPasswordDesc:
                "Account {account} was created and added to the selected unit. One-time temporary password:",
            createPasswordOnce:
                "This password is shown once: it cannot be viewed again after closing, so copy it now and hand it over.",
            createCopy: "Copy",
            createCopied: "Copied",
            createDone: "I saved it, close",
        },
    },
};
