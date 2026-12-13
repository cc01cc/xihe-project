/**
 * 表单字段的判据与文案（单一规则表）。
 *
 * <p>判据用 valibot 表达 —— 本包 `src/services/apiPayload*.ts` 校验服务端载荷时用的是同一套，
 * 不再自造一套「required/trim/maxLength/pattern/custom」的谓词引擎。本文件只管两件事：
 * 一个字段**由什么构成**（schema），以及每类问题**说哪句话**（`messages`）。</p>
 *
 * <p>不变量：schema 里每个 `addIssue` 的 `message` 必须是 `FieldIssueCode`。引擎拿它查文案，
 * 未登记的值直接抛错 —— 配置错误不静默成空串。</p>
 *
 * <p>helper text 只在这里留 `hintKey`，文案本体仍在 `messages/` 里；本表不复制一份中英文字面量。</p>
 */
import type * as v from "valibot";
import { check, maxLength, pipe, rawCheck, regex, string, trim } from "valibot";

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

export interface FieldRuleSpec {
    id: FormFieldRuleId;
    /** 判据。`addIssue` 的 `message` 用 `FieldIssueCode`，由引擎折成文案。 */
    schema: v.GenericSchema<string, string>;
    /** 是否先 trim（提交/回显用 `normalizedValue`；CP 对 label 会 trim、对 connection key 不会）。 */
    trim: boolean;
    /** 跨字段重名判定（schema 管不了，需要同作用域的既有值）。 */
    unique?: {
        messageKey: I18nKey;
        normalize?: (value: string) => string;
    };
    /** code → 文案；schema 报出的 code 必须在这里有文案。 */
    messages: Partial<Record<FieldIssueCode, I18nKey>>;
    /** 服务端错误码 → 同一规则/文案（两侧结论必须指向同一条规则）。 */
    server?: {
        invalid?: string;
        duplicate?: string;
    };
    /** helper text 的 i18n 键（文案本体只在 `messages/` 里）。 */
    hintKey?: I18nKey;
}

/** C0/C1 与控制行/段分隔符：表单不接受用户粘贴进来的不可见控制字符。 */
// eslint-disable-next-line no-control-regex -- 这里就是要拦 C0/C1 与 Unicode 行/段分隔符
const CONTROL_CHARACTERS = /[\u0000-\u001f\u007f\u2028\u2029]/;

/**
 * 判据动作一律**工厂函数**：`v.pipe` 只从内联调用里推断动作的输入类型，
 * 提成常量会把后续动作退化成 `unknown`，整条管道的输出类型就丢了。
 */
// 用 `v.check` 而不是 `v.nonEmpty`：后者的输入是 `LengthInput` 联合，提成工厂后与 `string` 管道对不上；
// 本表只处理字符串，判据写成字符串谓词，类型链才不会在中间退化成 `unknown`。
const nonEmpty = () => check((value: string) => value.length > 0, "required");

/** 控制字符判定排在长度之前，与历史顺序一致（同一字段只提示最靠前的一条）。 */
const noControl = () =>
    check((value: string) => !CONTROL_CHARACTERS.test(value), "control-character");

/**
 * 长度按 Unicode 码点计。
 *
 * <p>`v.maxLength` 数的是 UTF-16 长度（`String#length`），连接名称这类上限按码点算，
 * 所以这里单独用一个 raw check —— 判据仍是 valibot 的动作，不回到手写引擎。</p>
 */
function codePointMax(max: number) {
    return rawCheck<string>(({ dataset, addIssue }) => {
        if (dataset.typed && Array.from(dataset.value).length > max) {
            addIssue({ message: "max-length" });
        }
    });
}

/** 交给既有单一实现（`principalName.ts`）的规则：`null` 合法，否则把错误码交给引擎取文案。 */
function customCheck(predicate: (value: string) => FieldIssueCode | null) {
    return rawCheck<string>(({ dataset, addIssue }) => {
        if (!dataset.typed) return;
        const code = predicate(dataset.value);
        if (code) addIssue({ message: code });
    });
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
        schema: pipe(
            string(),
            nonEmpty(),
            maxLength(64, "max-length"),
            regex(/^[a-z0-9]+(?:-[a-z0-9]+)*$/, "pattern"),
        ),
        trim: false,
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
    },
    "provider.label": {
        id: "provider.label",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(40)),
        trim: true,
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
        schema: pipe(
            string(),
            trim(),
            customCheck((value) => {
                if (!value) return null;
                try {
                    const url = new URL(value);
                    return url.protocol === "http:" || url.protocol === "https:" ? null : "invalid";
                } catch {
                    return "invalid";
                }
            }),
        ),
        trim: true,
        messages: {
            invalid: "settings.providerHub.modelDiscoveryUrlInvalid",
        },
    },
    "provider.proxySelection": {
        id: "provider.proxySelection",
        schema: pipe(string(), trim(), nonEmpty(), regex(/^(system|direct)$/, "pattern")),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            pattern: "settings.providerHub.proxySelectionHint",
        },
    },
    // Runtime download proxy entry: the key addresses a registry row, so it must be a
    // plain token; the URL is http-only because the download path supports http proxies only.
    "instance.nodeProxyKey": {
        id: "instance.nodeProxyKey",
        schema: pipe(string(), trim(), nonEmpty(), regex(/^[A-Za-z0-9._-]+$/, "pattern")),
        trim: true,
        messages: {
            required: "settings.downloadProxy.entryKeyRequired",
            pattern: "settings.downloadProxy.entryKeyInvalid",
        },
    },
    "instance.nodeProxyUrl": {
        id: "instance.nodeProxyUrl",
        schema: pipe(
            string(),
            trim(),
            nonEmpty(),
            customCheck((value) => {
                if (!value) return null;
                try {
                    const url = new URL(value);
                    if (url.protocol !== "http:") return "invalid";
                    return url.hostname && url.port ? null : "invalid";
                } catch {
                    return "invalid";
                }
            }),
        ),
        trim: true,
        messages: {
            required: "settings.downloadProxy.entryUrlRequired",
            invalid: "settings.downloadProxy.entryUrlInvalid",
        },
    },
    "instance.nodeProxyCredential": {
        id: "instance.nodeProxyCredential",
        schema: pipe(string(), trim()),
        trim: true,
        messages: {},
    },
    "instance.nodeProxyNoProxy": {
        id: "instance.nodeProxyNoProxy",
        schema: pipe(
            string(),
            trim(),
            customCheck((value) => {
                if (!value) return null;
                return /^[^,]+(?:,[^,]+)*$/.test(value.replace(/\s/g, "")) ? null : "pattern";
            }),
        ),
        trim: true,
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
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(120)),
        trim: true,
        messages: {
            required: "validation.principalNameRequired",
            "max-length": "validation.nameTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "workspaceForm.rootPath": {
        id: "workspaceForm.rootPath",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), maxLength(1024, "max-length")),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "max-length": "validation.pathTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "workspaceForm.description": {
        id: "workspaceForm.description",
        schema: pipe(string(), trim(), noControl(), codePointMax(500)),
        trim: true,
        messages: {
            "max-length": "validation.descriptionTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "principal.name": {
        id: "principal.name",
        schema: pipe(
            string(),
            customCheck((value) => principalNameError(value)),
        ),
        trim: false,
        messages: {
            required: "validation.principalNameRequired",
            whitespace: "validation.principalNameWhitespace",
            pattern: "validation.principalNamePattern",
        },
        hintKey: "validation.nameAllowed",
    },
    /**
     * The editable persona. Optional and free-form; the only hard constraint is
     * the CP-side bound (65536 characters), mirrored here so the form fails fast instead of 400ing.
     */
    "principal.systemPrompt": {
        id: "principal.systemPrompt",
        schema: pipe(string(), codePointMax(65_536)),
        trim: false,
        messages: {
            "max-length": "agentPrincipalDetail.personaTooLong",
        },
    },
    "agent.memoryId": {
        id: "agent.memoryId",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(200)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "max-length": "chat.guidanceErrorTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "agent.breakGlassReason": {
        id: "agent.breakGlassReason",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(500)),
        trim: true,
        messages: {
            required: "workspace.agentMemoryBreakGlassReasonRequired",
            "max-length": "chat.guidanceErrorTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    "agent.breakGlassConfirm": {
        id: "agent.breakGlassConfirm",
        schema: pipe(
            string(),
            trim(),
            customCheck((value) => (value === "true" ? null : value ? "invalid" : "required")),
        ),
        trim: true,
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
        schema: pipe(string(), trim(), noControl(), codePointMax(64)),
        trim: true,
        messages: {
            "max-length": "validation.nameTooLong",
            "control-character": "validation.controlCharacter",
        },
    },
    username: {
        id: "username",
        schema: pipe(
            string(),
            customCheck((value) => {
                const error = usernameError(value);
                return error === "length" ? "max-length" : error;
            }),
        ),
        trim: false,
        messages: {
            required: "validation.principalNameRequired",
            whitespace: "validation.principalNameWhitespace",
            "max-length": "validation.usernameTooLong",
            pattern: "validation.principalNamePattern",
        },
        hintKey: "register.usernameRule",
    },
    /**
     * 新建人类成员的邮箱。CP `POST /api/v1/users` 只把 `email` 列为必填，
     * 本规则镜像它的形状（非空 + 单个 @ 的邮箱格式）；唯一性仍由服务端 409 EMAIL_TAKEN 判，
     * 本地预判只负责「别把明显错的邮箱发出去」。
     */
    "orgMember.email": {
        id: "orgMember.email",
        schema: pipe(
            string(),
            trim(),
            nonEmpty(),
            maxLength(254, "max-length"),
            regex(/^[^\s@]+@[^\s@]+\.[^\s@]+$/, "pattern"),
        ),
        trim: true,
        messages: {
            required: "orgMembers.createEmailRequired",
            pattern: "orgMembers.createEmailInvalid",
            "max-length": "orgMembers.createEmailInvalid",
        },
    },
};

/** 有 helper text 的规则，供设置页按规则 id 取提示位（文案本体在 `messages/`）。 */
export const FORM_RULE_HINTS = (Object.values(FORM_FIELD_RULES) as FieldRuleSpec[])
    .filter((rule): rule is FieldRuleSpec & { hintKey: I18nKey } => rule.hintKey !== undefined)
    .map((rule) => ({ ruleId: rule.id, hintKey: rule.hintKey }));
