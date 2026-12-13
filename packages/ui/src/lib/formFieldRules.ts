/**
 * 表单字段的规则类型与单一规则表。
 *
 * <p>从 `formValidation.ts` 抽出：规则表是数据密集区，验证逻辑（`validateField` /
 * `validateForm` / 服务端错误映射）留在原文件；两侧都从本模块取同一份规则表。</p>
 */
import { principalNameError, usernameError } from "./principalName";
import type { I18nKey } from "@/i18n/generated/I18nKey";

export type FormFieldRuleId =
    | "provider.connectionKey"
    | "provider.label"
    | "provider.modelDiscoveryUrl"
    | "provider.proxySelection"
    | "workspaceForm.name"
    | "workspaceForm.rootPath"
    | "workspaceForm.description"
    | "principal.name"
    | "principal.systemPrompt"
    | "agent.memoryId"
    | "agent.breakGlassReason"
    | "agent.breakGlassConfirm"
    | "orgMember.email"
    | "instance.nodeProxyKey"
    | "instance.nodeProxyUrl"
    | "instance.nodeProxyCredential"
    | "instance.nodeProxyNoProxy"
    | "instance.auditFilter"
    | "username";

export type FieldIssueCode =
    | "required"
    | "whitespace"
    | "invalid"
    | "max-length"
    | "pattern"
    | "control-character"
    | "duplicate";

export interface FieldRuleHint {
    zh: string;
    en: string;
}

export interface FieldRuleSpec {
    id: FormFieldRuleId;
    required: boolean;
    /** 是否先 trim 再判定/提交（服务端对 label 会 trim，对 connection key 不会）。 */
    trim: boolean;
    maxLength?: number;
    /** 长度按 Unicode 码点计算（连接名称上限是码点，不是 UTF-16 长度）。 */
    maxLengthUnit?: "code-point" | "utf16";
    pattern?: RegExp;
    forbidControlCharacters?: boolean;
    /** 交给既有单一实现（`principalName.ts`）的规则，不再复制一份正则。 */
    custom?: (value: string) => FieldIssueCode | null;
    unique?: {
        messageKey: I18nKey;
        normalize?: (value: string) => string;
    };
    messages: Partial<Record<FieldIssueCode, I18nKey>>;
    /** 服务端错误码 → 同一规则/文案（两侧结论必须指向同一条规则）。 */
    server?: {
        invalid?: string;
        duplicate?: string;
    };
    /** 有 helper text 的字段：key + 逐字文案（测试钉住 i18n 与这里一致）。 */
    hintKey?: string;
    hint?: FieldRuleHint;
}

/**
 * 单一规则表。新增字段时先在这里加一行，再把 helper text 与 i18n 对齐。
 *
 * 约束来源（不是猜测）：
 * - `provider.connectionKey`：CP `ProviderConnectionService:43-44,671-677`
 *   (`[a-z0-9]+(?:-[a-z0-9]+)*`, 1–64)；重复键在 `:227-230` 的 `PROVIDER_CONNECTION_KEY_CONFLICT`。
 * - `provider.label`：CP `ProviderConnectionService:47-48,862-875`
 *   （trim 后 1–40 码点、禁控制字符）；重复名称 `:888-899` 忽略大小写。
 * - `principal.name` / `username`：`principalName.ts`（与 CP `NameFormat` 同源）。
 */
export const FORM_FIELD_RULES: Record<FormFieldRuleId, FieldRuleSpec> = {
    "provider.connectionKey": {
        id: "provider.connectionKey",
        required: true,
        trim: false,
        maxLength: 64,
        maxLengthUnit: "utf16",
        pattern: /^[a-z0-9]+(?:-[a-z0-9]+)*$/,
        unique: { messageKey: "settings.providerHub.toastLabelConflict" },
        messages: {
            required: "settings.providerHub.toastKeyInvalid",
            "max-length": "settings.providerHub.toastKeyInvalid",
            pattern: "settings.providerHub.toastKeyInvalid",
            invalid: "settings.providerHub.toastKeyInvalid",
            duplicate: "settings.providerHub.toastLabelConflict",
        },
        server: {
            invalid: "PROVIDER_CONNECTION_KEY_INVALID",
            duplicate: "PROVIDER_CONNECTION_KEY_CONFLICT",
        },
        hintKey: "settings.providerHub.keyHint",
        hint: {
            zh: "小写字母、数字和连字符；同一模型服务/作用域内不可重复。保存后不可修改。",
            en: "Lowercase letters, digits, and hyphens; unique per model service/scope. Cannot be changed after saving.",
        },
    },
    "provider.label": {
        id: "provider.label",
        required: true,
        trim: true,
        maxLength: 40,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        unique: {
            messageKey: "settings.providerHub.toastLabelConflict",
            normalize: (value) => value.trim().toLowerCase(),
        },
        messages: {
            required: "settings.providerHub.toastLabelRequired",
            invalid: "settings.providerHub.toastLabelInvalid",
            "max-length": "settings.providerHub.toastLabelTooLong",
            "control-character": "settings.providerHub.toastLabelControl",
            duplicate: "settings.providerHub.toastLabelConflict",
        },
        server: {
            invalid: "PROVIDER_CONNECTION_INVALID",
            duplicate: "PROVIDER_CONNECTION_LABEL_CONFLICT",
        },
    },
    /**
     * 连接级模型列表地址（可选）。只接受 http(s)；空值合法
     * （调用方回落到 `{baseUrl}/models`）。CP 尚未提供该列，提交面由 ProviderHub 显式拦截。
     */
    "provider.modelDiscoveryUrl": {
        id: "provider.modelDiscoveryUrl",
        required: false,
        trim: true,
        custom: (value) => {
            if (!value) return null;
            try {
                const url = new URL(value);
                return url.protocol === "http:" || url.protocol === "https:" ? null : "invalid";
            } catch {
                return "invalid";
            }
        },
        messages: {
            invalid: "settings.providerHub.modelDiscoveryUrlInvalid",
        },
    },
    "provider.proxySelection": {
        id: "provider.proxySelection",
        required: true,
        trim: true,
        pattern: /^(system|direct)$/,
        messages: {
            required: "validation.fieldRequired",
            pattern: "settings.providerHub.proxySelectionHint",
        },
    },
    // Runtime download proxy entry: the key addresses a registry row, so it must be a
    // plain token; the URL is http-only because the download path supports http proxies only.
    "instance.nodeProxyKey": {
        id: "instance.nodeProxyKey",
        required: true,
        trim: true,
        custom: (value) => {
            if (!value) return null;
            return /^[A-Za-z0-9._-]+$/.test(value) ? null : "pattern";
        },
        messages: {
            required: "settings.downloadProxy.entryKeyRequired",
            pattern: "settings.downloadProxy.entryKeyInvalid",
        },
    },
    "instance.nodeProxyUrl": {
        id: "instance.nodeProxyUrl",
        required: true,
        trim: true,
        custom: (value) => {
            if (!value) return null;
            try {
                const url = new URL(value);
                if (url.protocol !== "http:") return "invalid";
                return url.hostname && url.port ? null : "invalid";
            } catch {
                return "invalid";
            }
        },
        messages: {
            required: "settings.downloadProxy.entryUrlRequired",
            invalid: "settings.downloadProxy.entryUrlInvalid",
        },
    },
    "instance.nodeProxyCredential": {
        id: "instance.nodeProxyCredential",
        required: false,
        trim: true,
        messages: {},
    },
    "instance.nodeProxyNoProxy": {
        id: "instance.nodeProxyNoProxy",
        required: false,
        trim: true,
        custom: (value) => {
            if (!value) return null;
            return /^[^,]+(?:,[^,]+)*$/.test(value.replace(/\s/g, "")) ? null : "pattern";
        },
        messages: {
            pattern: "settings.downloadProxy.entryNoProxyInvalid",
        },
    },
    /**
     * 工作区创建向导只有一个配置页，名称 / 根目录 / 描述分别在输入时
     * 即时求值；这里补上工作区域的三条规则。CP 侧对 workspace 名称/路径没有额外格式规则，
     * 因此只做「必填 + 长度 + 控制字符」的可本地预判（服务端仍是最终权威）。
     */
    "workspaceForm.name": {
        id: "workspaceForm.name",
        required: true,
        trim: true,
        maxLength: 120,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        messages: {
            required: "validation.principalNameRequired",
            "max-length": "validation.nameTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "workspaceForm.rootPath": {
        id: "workspaceForm.rootPath",
        required: true,
        trim: true,
        maxLength: 1024,
        maxLengthUnit: "utf16",
        forbidControlCharacters: true,
        messages: {
            required: "validation.fieldRequired",
            "max-length": "validation.pathTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "workspaceForm.description": {
        id: "workspaceForm.description",
        required: false,
        trim: true,
        maxLength: 500,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        messages: {
            "max-length": "validation.descriptionTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "principal.name": {
        id: "principal.name",
        required: true,
        trim: false,
        custom: principalNameError,
        messages: {
            required: "validation.principalNameRequired",
            whitespace: "validation.principalNameWhitespace",
            pattern: "validation.principalNamePattern",
        },
        hintKey: "validation.nameAllowed",
        hint: {
            zh: "允许：英文字母 / 中文汉字 / 数字，且不能以数字开头",
            en: "Allowed: letters / Chinese characters / digits, not starting with a digit",
        },
    },
    /**
     * The editable persona. Optional and free-form; the only hard constraint is
     * the CP-side bound (65536 characters), mirrored here so the form fails fast instead of 400ing.
     */
    "principal.systemPrompt": {
        id: "principal.systemPrompt",
        required: false,
        trim: false,
        maxLength: 65_536,
        maxLengthUnit: "code-point",
        messages: {
            "max-length": "agentPrincipalDetail.personaTooLong",
        },
    },
    "agent.memoryId": {
        id: "agent.memoryId",
        required: true,
        trim: true,
        maxLength: 200,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        messages: {
            required: "validation.fieldRequired",
            "max-length": "chat.guidanceErrorTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "agent.breakGlassReason": {
        id: "agent.breakGlassReason",
        required: true,
        trim: true,
        maxLength: 500,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        messages: {
            required: "workspace.agentMemoryBreakGlassReasonRequired",
            "max-length": "chat.guidanceErrorTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "agent.breakGlassConfirm": {
        id: "agent.breakGlassConfirm",
        required: true,
        trim: true,
        custom: (value) => (value === "true" ? null : value ? "invalid" : "required"),
        messages: {
            required: "validation.fieldRequired",
            invalid: "workspace.agentMemoryBreakGlassConfirm",
        },
    },
    /**
     * The instance audit page's two exact-match filters. They are optional, and the only
     * real constraints are the ones the CP query carries: no control characters, and the
     * `audit_logs.action` / `resource_type` column bound (64). Anything stricter would invent a
     * contract the route does not have.
     */
    "instance.auditFilter": {
        id: "instance.auditFilter",
        required: false,
        trim: true,
        maxLength: 64,
        maxLengthUnit: "code-point",
        forbidControlCharacters: true,
        messages: {
            "max-length": "validation.nameTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    username: {
        id: "username",
        required: true,
        trim: false,
        custom: (value) => {
            const error = usernameError(value);
            return error === "length" ? "max-length" : error;
        },
        messages: {
            required: "validation.principalNameRequired",
            whitespace: "validation.principalNameWhitespace",
            "max-length": "validation.usernameTooLong",
            pattern: "validation.principalNamePattern",
        },
        hintKey: "register.usernameRule",
        hint: {
            zh: "英文字母 / 中文汉字 / 数字，且不能以数字开头",
            en: "letters / Chinese characters / digits, not starting with a digit",
        },
    },
    /**
     * 新建人类成员的邮箱。CP `POST /api/v1/users` 只把 `email` 列为必填，
     * 本规则镜像它的形状（非空 + 单个 @ 的邮箱格式）；唯一性仍由服务端 409 EMAIL_TAKEN 判，
     * 本地预判只负责「别把明显错的邮箱发出去」。
     */
    "orgMember.email": {
        id: "orgMember.email",
        required: true,
        trim: true,
        maxLength: 254,
        pattern: /^[^\s@]+@[^\s@]+\.[^\s@]+$/,
        messages: {
            required: "orgMembers.createEmailRequired",
            pattern: "orgMembers.createEmailInvalid",
            "max-length": "orgMembers.createEmailInvalid",
        },
    },
};

/** 扫描器与业务页共用的标记：受控输入接入共享校验器时带上规则 id。 */
