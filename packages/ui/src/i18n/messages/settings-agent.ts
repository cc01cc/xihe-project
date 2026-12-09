/**
 * task-1062 · settings 域分片（根键 `settings`），属 智能体模板/角色/审批模式/分组配置/超时字段。
 * 分组与键归属的唯一来源是 `settings.shards.json`；本文件由
 * `scripts/split-i18n-messages.mjs --shard settings --write` 生成，勿手改。
 */
export const i18nRoot = "settings";

export const shardMessages = {
    "zh-Hans": {
        domainLogging: "日志设置",
        domainApprovalPolicy: "审批策略",
        fieldApprovalMode: "审批模式",
        fieldApprovalAskActionClasses: "需要审批的操作类（JSON 数组）",
        domainAgentTemplates: "智能体模板与角色",
        agentTemplatesHeading: "此配置层的智能体模板",
        agentTemplateSnapshotNote:
            "创建智能体主体时会冻结角色、提示词、工具模式和可选模型设定；提供方密钥不属于模板。模板变更不会改写既有智能体主体。",
        agentTemplateCreate: "创建模板",
        agentTemplateEdit: "编辑模板",
        agentTemplateName: "名称",
        agentTemplateDescription: "描述",
        agentTemplatePrompt: "系统提示词",
        agentTemplateToolMode: "工具模式",
        agentTemplateToolModeNone: "未启用",
        agentTemplateToolModeWorkspace: "工作区工具",
        agentTemplateToolModeRaw: "工具模式（原始值）",
        agentTemplateTechDetails: "技术详情",
        agentTemplateTechId: "模板 ID",
        agentTemplateTechPreset: "权限预设",
        agentTemplateRole: "权限预设",
        agentTemplateNoRole: "不使用预设",
        agentTemplateProvider: "提供方（可选）",
        agentTemplateModel: "模型（可选）",
        agentTemplateRequired: "模板名称和系统提示词不能为空",
        agentTemplateConfigInvalid: "当前层模板配置格式无效，已禁用写入以避免覆盖数据",
        agentTemplateSaveFailed: "保存未成功，编辑内容已保留，可重试",
        agentTemplateSaved: "模板已保存到当前配置层",
        agentTemplateDeleted: "模板已从当前配置层删除；既有智能体主体快照保留",
        agentTemplateConfirmDelete: "再次点击确认删除",
        agentTemplateEmpty: "当前配置层还没有模板",
        agentRoleCreate: "创建权限预设",
        agentRoleEdit: "编辑权限预设",
        agentRoleName: "预设名称",
        agentRoleResource: "资源",
        agentRolePermission: "权限项",
        agentRoleAddPermission: "添加权限项",
        agentRoleRequired: "预设名称不能为空",
        agentRoleSaved: "权限预设已保存到当前配置层",
        agentRoleDeleted: "权限预设已从当前配置层删除",
        agentRoleNoPermissions: "未授予权限",
        approvalModeManual: "手动审批（ask 交人确认）",
        approvalModeAuto: "自动放行（ask 自动放行，deny 与能力边界仍生效）",
        domainJobPolicy: "Job 运行时限",
        // task-227「合页不合域」：组页标题 + 一句「为什么三段在一页」的说明（用户判据是
        // 「同一对象的相关配置一屏可达、零路由跳转」，不是「三个 tab 少点两次」）。
        groupModelConfig: "模型配置",
        groupModelConfigDesc:
            "连接与上下文策略两段在同一页，改完一段可直接看下一段；每段仍按各自的域单独保存。",
        // task-485 / task-226 ③「智能体模板与角色应该放到智能体配置里」：智能体配置组页
        // （两段：模板与角色 / 运行阈值；**域不合并**，各自按域保存与锁定）。
        groupAgentConfig: "智能体配置",
        groupAgentConfigDesc:
            "智能体模板与角色、运行阈值两段在同一页；模板与角色按域保存，运行阈值仍是工作区可写的治理项。",
        fieldDefaultTimeoutSecs: "默认时限（秒）",
        fieldMaxTimeoutSecs: "上限（秒，0 = 未设上限）",
        contextTemplate: {
            layerInstance: "实例层",
            layerWorkspace: "工作区层",
            layerUser: "个人层",
        },
    },
    en: {
        domainLogging: "Logging",
        domainApprovalPolicy: "Approval Policy",
        fieldApprovalMode: "Approval mode",
        fieldApprovalAskActionClasses: "Action classes requiring approval (JSON array)",
        domainAgentTemplates: "Agent Templates and Roles",
        agentTemplatesHeading: "Agent templates in this config layer",
        agentTemplateSnapshotNote:
            "Creating a principal freezes its role, prompt, tool mode, and optional model settings. Provider secrets are not template fields. Template edits do not change existing principals.",
        agentTemplateCreate: "Create template",
        agentTemplateEdit: "Edit template",
        agentTemplateName: "Name",
        agentTemplateDescription: "Description",
        agentTemplatePrompt: "System prompt",
        agentTemplateToolMode: "Tool mode",
        agentTemplateToolModeNone: "Disabled",
        agentTemplateToolModeWorkspace: "Workspace tools",
        agentTemplateToolModeRaw: "Tool mode (raw value)",
        agentTemplateTechDetails: "Technical details",
        agentTemplateTechId: "Template ID",
        agentTemplateTechPreset: "Permission preset",
        agentTemplateRole: "Permission preset",
        agentTemplateNoRole: "No preset",
        agentTemplateProvider: "Provider (optional)",
        agentTemplateModel: "Model (optional)",
        agentTemplateRequired: "Template name and system prompt are required",
        agentTemplateConfigInvalid:
            "This layer has invalid template data; writes are disabled to prevent overwriting it",
        agentTemplateSaveFailed:
            "The save did not complete; your edits are retained and can be retried",
        agentTemplateSaved: "Template saved to this config layer",
        agentTemplateDeleted:
            "Template deleted from this config layer; existing principal snapshots are retained",
        agentTemplateConfirmDelete: "Click again to confirm deletion",
        agentTemplateEmpty: "No templates in this config layer",
        agentRoleCreate: "Create permission preset",
        agentRoleEdit: "Edit permission preset",
        agentRoleName: "Preset name",
        agentRoleResource: "Resource",
        agentRolePermission: "Permission",
        agentRoleAddPermission: "Add permission",
        agentRoleRequired: "Preset name is required",
        agentRoleSaved: "Permission preset saved to this config layer",
        agentRoleDeleted: "Permission preset deleted from this config layer",
        agentRoleNoPermissions: "No permissions granted",
        approvalModeManual: "Manual (ask waits for a person)",
        approvalModeAuto: "Auto allow (ask is allowed; deny and capability limits still apply)",
        domainJobPolicy: "Job Timeout",
        groupModelConfig: "Model configuration",
        groupModelConfigDesc:
            "Connections and context policy on one page: edit one section and read the next without leaving the page. Each section still saves through its own config domain.",
        groupAgentConfig: "Agent configuration",
        groupAgentConfigDesc:
            "Agent templates and roles, plus runtime thresholds, on one page. Templates and roles save through their own config domain; runtime thresholds stay workspace-writable governance.",
        fieldDefaultTimeoutSecs: "Default timeout (seconds)",
        fieldMaxTimeoutSecs: "Max timeout (seconds, 0 = no cap)",
        contextTemplate: {
            layerInstance: "Instance layer",
            layerWorkspace: "Workspace layer",
            layerUser: "Personal layer",
        },
    },
};
