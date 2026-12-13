/**
 * 「域面板」逐行的**语义判定**与控件辅助：锁定 / 可写 / 层属 / 只读态取值 / 继承徽标跳转 /
 * 占位文案 / 候选漂移 / 草稿绑定。
 *
 * <p>从 `ConfigDomainPanel.vue` 抽出：这一层只读 `props` 与草稿 ref，不持有模板状态；
 * 组件本体保留展开态、草稿初始化与锚点落地。判据与注释随实现原样搬家，行为不变。</p>
 */
import { ref } from "vue";
import type { ComputedRef, Ref } from "vue";
import type { Router } from "vue-router";
import type { ConfigDomain, ConfigKeyMeta, ConfigLayer } from "../../stores/config";
import { isInstanceOnlyForUser, settingsDomainPath } from "../../lib/settingsIa";
import { formatJsonText } from "./jsonFieldFormat";
import { isMaskedFieldKey } from "./configDraft";
import { decomposeDefaults } from "./contextPolicyForm";
import { sourceDisplayForField, sourceMetaKey, sourceTextForKey } from "./configSourceDisplay";
import type { DomainField } from "./ConfigDomainPanel.vue";

/** `t()` 的最小形状；调用方传 `useI18n()` 的 `t` / `te`，保持响应式。 */
export type Translate = (key: string, named?: Record<string, unknown>) => string;
export type HasMessage = (key: string) => boolean;

/** 组件 props 的结构形状（模块只读，不复制默认值）。 */
export interface DomainPanelProps {
    domain: string;
    title: string;
    entries: Record<string, string>;
    readonly?: boolean;
    summary?: string;
    schema: DomainField[];
    envLocked?: Record<string, string>;
    note?: string;
    meta?: Record<string, ConfigKeyMeta>;
    serverErrors?: Record<string, string>;
    layer?: ConfigLayer;
    userEntries?: Record<string, string>;
    effective?: Record<string, string>;
}

interface FieldRulesContext {
    props: DomainPanelProps;
    t: Translate;
    te: HasMessage;
    /** 逐字段编辑草稿（组件持有，这里读写同一份）。 */
    editing: Ref<Record<string, string>>;
    /** 当前域的字段表（含默认参与者字段）。 */
    panelSchema: ComputedRef<DomainField[]>;
    router: Router;
}

/** Sentinel option value that flips a select into free-text mode . */
export const CUSTOM_OPTION = "__custom__";

export function useConfigDomainFieldRules(ctx: FieldRulesContext) {
    const { props, t, te, editing, panelSchema, router } = ctx;

    const customMode = ref<Record<string, boolean>>({});

    function isLocked(key: string): boolean {
        return (
            (!!props.envLocked && key in props.envLocked) ||
            !!props.meta?.[key]?.locked ||
            !!props.meta?.[key]?.adminLocked
        );
    }

    /** administrator lock (distinct from the deployment env overlay). */
    function isAdminLocked(key: string): boolean {
        return !!props.meta?.[key]?.adminLocked && !props.meta?.[key]?.locked;
    }

    /** server-judged writability; absent meta keeps it writable. */
    function isWritable(key: string): boolean {
        const item = props.meta?.[key];
        return !item || item.writable;
    }

    /**
     * 字段块改走 `Field` 组件族。
     *
     * <p>**分工**（实测，不是取舍）：`src/components/ui/field` 是 shadcn-vue 的静态展示族，
     * 导出 `Field`/`FieldLabel`/`FieldDescription`/`FieldError` 等，**没有** `FieldRoot`/`FieldControl`；
     * 带 value 绑定与校验上下文的 `FieldRoot`/`FieldControl`/`FieldError` 只有 `reka-ui` 提供。
     * 所以标签用 vendor `FieldLabel`（`<label>`，`for` 指向控件）、描述用 vendor
     * `FieldDescription`，number 字段那套 reka 校验链**原样保留**（行为与 `config-number-error-*`
     * testid 都不动）。可寻址性不变：`config-field-*` / `config-source-*` / `config-source-jump-*`
     * 全部保号，文案不改。
     */

    /** 该字段这一行是否真的渲染了可交互控件（只读/锁定态只有一个取值 span）。 */
    function hasControl(field: DomainField): boolean {
        return !props.readonly && !isLocked(field.key);
    }

    /** 控件 id —— `FieldLabel` 的 `for` 指向它，点标签即聚焦控件。 */
    function controlId(field: DomainField): string {
        return `config-ctl-${props.domain}-${field.key}`;
    }

    /**
     *  「同域内不同键不同层」——逐键层属不是整域一个徽标。
     *
     * 判定来源是 CP 的 `ConfigService`，UI 不复制键清单：
     * - 实例层：`GET /config/{domain}/meta?layer=instance` 的 `overridable` 为 false 就是「只在实例层生效」
     *  （`ConfigService.java:580-583`：`overridable = instanceLayer && !isInstanceOnlyKey(...) && ...`）。
     *  这会同时覆盖「逐键实例专属」（`INSTANCE_ONLY_KEYS` 12 键）与「整域实例专属」
     *  （`INSTANCE_ONLY_DOMAINS` / 非 user/workspace 可写域）。
     * - 非实例层：CP `ConfigService.java:564-566` 直接 `continue`，这些键根本不在 meta 里，所以退回本表单
     *  退回本表单的 `instanceOnly` 标记（schema 侧与 CP 的 8 个键一一对应）。
     */
    function isInstanceOnlyField(field: DomainField): boolean {
        if (props.layer === "instance") {
            const item = props.meta?.[field.key];
            if (item) return item.overridable === false;
            return field.instanceOnly === true;
        }
        return field.instanceOnly === true;
    }

    /** 非实例层里实例专属键是只读行。 */
    function isLayerReadonly(field: DomainField): boolean {
        return props.layer !== "instance" && isInstanceOnlyField(field);
    }

    function isLayerReadonlyKey(key: string): boolean {
        const field = panelSchema.value.find((item) => item.key === key);
        return field ? isLayerReadonly(field) : false;
    }

    /**
     * 行级只读：整域只读（readonly prop）或该键在本层不可写（实例专属键落到下层）。
     * 只用于「禁用控件 / 隐藏写操作按钮」，**不**用来切换输入控件与纯文本 —— 控件仍渲染并置灰，
     * 用户才看得出「这一行存在、但你不能改」（design §5.1 只读态）。
     */
    function fieldReadonly(field: DomainField): boolean {
        return props.readonly === true || isLayerReadonly(field);
    }

    /**
     * P2-6：JSON / textarea 类字段是**多行值**，只读态不能按单行截断。
     *
     * <p>实测（`evidence/2026-11-11-settings-p2/p02-probe.json`）：同一字段在可编辑态是
     * `<textarea rows="3">`（74 px、318 字符完整可见），但整域只读或实例专属键落到下层时，
     * `v-else` 分支用 `truncate` 的单行 span 呈现 ⇒ 200+ 字符的 JSON 只看得见第一行。
     * 所以只给这两类放开换行；其余类型保持单行截断（行高一致、表格不塌）。</p>
     */
    function isMultilineValueField(field: DomainField): boolean {
        return field.type === "json" || field.type === "textarea";
    }

    /**
     * **只读态的 JSON 也按「载入即格式化」显示**。
     *
     * <p>为什么补这一路：格式化此前只发生在 `JsonFieldEditor`（可编辑态）里，而只读分支渲染的是
     * 原文 span。于是「整域只读 / 层只读」时单行 JSON 仍是一行长文本 ——
     * 用户看到的可读性取决于**存储里存得缩进没缩进**，而那不是他能控制的东西。</p>
     *
     * <p>为什么复用 `formatJsonText` 而不是就地 `JSON.parse`：它的失败语义已经是被 24 条单测钉住的
     * 「原样返回 + 给 error、绝不改写」，这里**只取 `text`**（只读态没有输入框可挂错误提示）。
     * 非法 JSON ⇒ 逐字节等于原文；空串 ⇒ 空串（外面仍回落 `settings.empty`）。</p>
     *
     * <p>**只影响显示**：`editing` 草稿、`props.entries`、save 载荷一律不动 —— 只读态本来也不发保存。</p>
     */
    function readonlyValueText(field: DomainField): string {
        const raw = editing.value[field.key] ?? "";
        if (field.type !== "json") return raw;
        return formatJsonText(raw).text;
    }

    function sourceDisplay(field: DomainField): ReturnType<typeof sourceDisplayForField> {
        return sourceDisplayForField(
            props.meta,
            field.key,
            props.layer,
            t,
            effectiveValue(field) !== "",
        );
    }

    function lockedValue(key: string): string {
        const envValue = props.envLocked?.[key] ?? "";
        // an admin lock shows the pinned instance value on the instance
        // layer; other layers only know the lock, not the value (the lock table
        // never stores values). Non-instance layers must not pass their own layer
        // entry off as the locked value .
        const adminValue =
            !envValue && props.layer === "instance" && isAdminLocked(key)
                ? (props.entries?.[key] ?? "")
                : "";
        const value = envValue || adminValue;
        if (value && isMaskedFieldKey(key)) {
            return value.length > 8 ? `${value.substring(0, 3)}****${value.slice(-4)}` : "****";
        }
        return value;
    }

    /**
     * 继承层徽标可点 + 锚点落地。
     *
     * <p>design.md:24 —— 被覆盖的继承层以浅色**可点**文字展示，点击跳到对应层同一条目并**短暂高亮**
     * （锚点 `#<setting-key>`）。「生效层」与「继承层」是两类：只有 `meta.source` 是**另一层**时才可点；
     * 生效层、`env`、`code` 都保持纯文本 —— 它们陈述事实，不是目的地。</p>
     *
     * <p>目标层只有 instance / user：它们是真实路由 `/settings/<layer>/<domain>`。</p>
     *
     * <p>**workspace 不是目标层**：CP `ConfigService.meta` 只在 `layer=workspace`
     * 视图里加载 workspace 行，`sourceFor` 因此只在该视图返回 `workspace`（`ConfigService.java:531-533,616-627`），
     * 而那里 workspace 是**生效层**、不该可点 ⇒ 真实世界不存在「继承自 workspace」的徽标。
     * 不要给它补跳转分支：一个永不执行的分支会让读者以为「用户层能看到工作区覆盖」。</p>
     */
    function jumpLayer(field: DomainField): "instance" | "user" | null {
        const key = sourceMetaKey(props.meta, field.key);
        if (!key) return null;
        const item = props.meta?.[key];
        if (!item || !props.layer) return null;
        if (item.source !== "instance" && item.source !== "user") return null;
        return item.source === props.layer ? null : item.source;
    }

    function jumpToSource(field: DomainField): void {
        const targetLayer = jumpLayer(field);
        if (!targetLayer) return;
        void router.push({
            path: settingsDomainPath(targetLayer, props.domain as ConfigDomain),
            hash: `#${field.key}`,
        });
    }

    /**
     * **实例层的反向可见性**。
     *
     * <p>契约（`docs/api/openapi.yaml:3093-3094`）给的做法是「merged 读生效值 + 用 `layer=user`
     * 检测覆盖」—— `ConfigKeyMeta` 里**没有**覆盖人字段，所以这个徽标只能 UI 侧派生：
     * instance 层有这一行（本面板正在编辑它），且**当前查看者的用户层**对同一键有显式行
     * ⇒ 该实例默认值对这个用户不生效。</p>
     *
     * <p>语义边界（别把它写成更强的断言）：CP 只允许读自己的 user 层 ⇒ 徽标能说的是
     * 「**你**的个人层覆盖了它」，不是「被 N 个用户覆盖」。`userEntries === undefined` 表示
     * user 层还没加载完 —— 那时**不画**徽标；把"不知道"画成"没有覆盖"正是本卡要修的缺陷类。</p>
     */
    function userOverrideActive(key: string): boolean {
        if (props.layer !== "instance" || !props.userEntries) return false;
        // 用户层没有这个域的路由（logging / approval-policy / job-policy 等实例专属域）⇒ 谈不上覆盖。
        if (isInstanceOnlyForUser(props.domain as ConfigDomain)) return false;
        if (key.startsWith("defaults.")) {
            const raw = props.userEntries.defaults;
            const leaf = key.slice("defaults.".length);
            return (
                raw !== undefined &&
                // oxlint-disable-next-line eslint/prefer-object-has-own -- 叶子在 defaults JSON；lib=ES2020
                Object.prototype.hasOwnProperty.call(decomposeDefaults(raw), leaf)
            );
        }
        // 本包 lib=ES2020，无 Object.hasOwn（同 runStateView.ts）
        // oxlint-disable-next-line eslint/prefer-object-has-own
        return Object.prototype.hasOwnProperty.call(props.userEntries, key);
    }

    /** 跳到用户层同一条目（复用 jumpToSource 的锚点 + 高亮机制，不另造一套跳转）。 */
    function jumpToUserOverride(key: string): void {
        void router.push({
            path: settingsDomainPath("user", props.domain as ConfigDomain),
            hash: `#${key}`,
        });
    }

    function fieldCandidates(field: DomainField): { label: string; value: string }[] {
        if (field.optionsFor) {
            const dependency = field.optionsDependsOn
                ? (editing.value[field.optionsDependsOn] ?? "")
                : "";
            return field.optionsFor(dependency);
        }
        return field.options ?? [];
    }

    /**
     *  I3 / design「目录更新处置矩阵」: any select whose stored value is
     * outside the current candidate set must be annotated (catalog removal must not
     * leave a blank, unlabelled field). The free-text escape stays allowCustom-only.
     */
    function isDrifted(field: DomainField): boolean {
        if (field.type !== "select") return false;
        const value = editing.value[field.key] ?? "";
        if (!value || customMode.value[field.key]) return false;
        return !fieldCandidates(field).some((option) => option.value === value);
    }

    /**
     * 本层草稿是否「未覆盖」。
     *
     * <p>层读面（`GET /config/{domain}?layer=`）**只返回显式覆盖行**，所以「entries 里没有这个键」
     * 是常态（继承），不等于「这个键没有值」。旧实现把两者都渲染成空 `<SelectValue />`，
     * 用户既看不出继承了什么，也看不出到底有没有配置。</p>
     */
    function draftUnset(field: DomainField): boolean {
        return (editing.value[field.key] ?? "") === "";
    }

    /**
     * 生效值。
     *
     * @returns `undefined` = 调用方没给这个域的合并读面（未加载 / 失败）；`""` = 给了，但该键
     *  确实没有生效值。两者必须分开 —— 前者维持旧渲染，后者才画「未设置」。
     */
    function effectiveValue(field: DomainField): string | undefined {
        if (!props.effective) return undefined;
        return props.effective[field.key] ?? "";
    }

    /** 生效值的显示文案：候选里有就用 label；不在候选（目录漂移 / 非法值）原样显示，绝不留空。 */
    function effectiveLabel(field: DomainField, value: string): string {
        const hit = fieldCandidates(field).find((option) => option.value === value);
        return hit ? hit.label : value;
    }

    /** `model-config` 叶子键 `defaults.<leaf>`（合并读面已由 flattenEffective 拆好）。 */
    function contextLeafOf(field: DomainField): string | null {
        if (props.domain !== "model-config") return null;
        if (!field.key.startsWith("defaults.")) return null;
        return field.key.slice("defaults.".length);
    }

    /** 每个键至少一句 tooltip（影响面）。 */
    function ctxFieldHint(field: DomainField): string | undefined {
        const leaf = contextLeafOf(field);
        if (!leaf) return undefined;
        const key = `settings.ctxHint.${leaf}`;
        return te(key) ? t(key) : undefined;
    }

    /** 留空 = 代码默认（显示值）/ 该键无默认（显式标注）；读面未加载则不画。 */
    function defaultPlaceholder(field: DomainField): string | undefined {
        if (!contextLeafOf(field) || !draftUnset(field)) return undefined;
        const effective = effectiveValue(field);
        if (effective === undefined) return undefined;
        if (effective === "") return t("settings.ctxNoDefault");
        return t("settings.ctxDefaultValue", { value: effectiveLabel(field, effective) });
    }

    /**
     * 控件 tooltip。：被上层固定时只说明「由 {层} 锁定」，不解释机制；
     * 数值上界不再由前端从 schema 推算（服务端拒绝消息负责给出真实边界）。
     */
    function controlTitle(field: DomainField): string | undefined {
        if (isLayerReadonly(field) || isAdminLocked(field.key)) {
            return t("settings.configLockedByLayer", { layer: t("settings.configSourceInstance") });
        }
        const hint = ctxFieldHint(field);
        return hint || undefined;
    }

    /**
     * 空草稿时 trigger 的占位文案 —— 继承态的唯一入口（模板只读这一个值）。
     *
     * <p>三种可见结果与卡面第 3 条一一对应：① 有生效值 ⇒「生效值（来源短语）」，例如
     * `INFO（代码默认）`；② 有合并读面但该键无生效值 ⇒「未设置」；③ 没有合并读面（未传 /
     * 加载失败）⇒ 维持旧渲染：`allowCustom` 给「未设置」，其余留空。</p>
     *
     * <p>模板侧配套：`:model-value` **不再拿 `__unset__` 当哨兵**（那会让空草稿命中「未设置」
     * 选项、trigger 渲染选项文案而不是继承值），统一送空串，两支都由这里的 placeholder 表达。</p>
     */
    function selectPlaceholder(field: DomainField): string {
        if (!draftUnset(field)) return "";
        if (contextLeafOf(field)) {
            return defaultPlaceholder(field) ?? "";
        }
        const effective = effectiveValue(field);
        if (effective === undefined) return field.allowCustom ? t("settings.notSet") : "";
        if (effective === "") return t("settings.notSet");
        const label = effectiveLabel(field, effective);
        // 来源短语取「来源类型短语」面（实例默认 / 工作区覆盖 / 代码默认），与继承行 badge 同一词表；
        // meta 缺失或来源是 none（本键没有值）时不硬贴来源，只显示值本身。
        const source = sourceTextForKey(
            props.meta,
            sourceMetaKey(props.meta, field.key) ?? field.key,
            t,
            "badge",
        );
        if (!source || source === t("settings.configSourceNone")) return label;
        return t("settings.configSelectInherited", { value: label, source });
    }

    /** 下拉里的「未设置」项 —— 有生效值时写明继承了什么，避免与同名具体值混淆。 */
    function unsetOptionLabel(field: DomainField): string {
        const effective = effectiveValue(field);
        if (!effective) return t("settings.notSet");
        return t("settings.configSelectUnsetInherited", {
            value: effectiveLabel(field, effective),
        });
    }

    function onSelectChange(field: DomainField, value: string) {
        if (field.allowCustom && value === CUSTOM_OPTION) {
            customMode.value = { ...customMode.value, [field.key]: true };
            return;
        }
        editing.value[field.key] = value;
    }

    function exitCustomMode(field: DomainField) {
        customMode.value = { ...customMode.value, [field.key]: false };
    }

    /**
     * 删除 ` M2` 的 `numberRule`。它把 `field.max` 直接写成
     * `${label} ≤ ${limit}`，等于前端自行推算并声明边界，与 DEV-017「边界只由服务端裁决、
     * 前端不推算」冲突。数值合法性现在只由服务端拒绝消息给出（见 serverErrors）。
     */
    function serverErrorFor(key: string): string | undefined {
        return props.serverErrors?.[key];
    }

    /** `<Input type="number">` 上的 `v-model` 会被 Vue 自动转成 number
     *  （`vModelText` 对 `type=number` 恒做 `castToNumber`），而本面板的编辑草稿**必须保持字符串**
     *  —— M2 起 save body 里所有值都是字符串，`ConfigDomainPanel.spec.ts` 的 TC8 钉的就是这条。
     *  所以这里手动绑定并显式 `String`。**别改回 `v-model`**，那会静默把 8192 变成数字。 */
    function onNumberDraft(key: string, v: string | number | null | undefined) {
        editing.value[key] = v === null || v === undefined || v === "" ? "" : String(v);
    }

    return {
        customMode,
        isLocked,
        isAdminLocked,
        isWritable,
        hasControl,
        controlId,
        isInstanceOnlyField,
        isLayerReadonly,
        isLayerReadonlyKey,
        fieldReadonly,
        isMultilineValueField,
        readonlyValueText,
        sourceDisplay,
        lockedValue,
        jumpLayer,
        jumpToSource,
        userOverrideActive,
        jumpToUserOverride,
        fieldCandidates,
        isDrifted,
        draftUnset,
        effectiveValue,
        effectiveLabel,
        contextLeafOf,
        ctxFieldHint,
        defaultPlaceholder,
        controlTitle,
        selectPlaceholder,
        unsetOptionLabel,
        onSelectChange,
        exitCustomMode,
        serverErrorFor,
        onNumberDraft,
    };
}
