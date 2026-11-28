<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import type { ConfigDomain, ConfigKeyMeta, ConfigLayer } from "../../stores/config";
import { isInstanceOnlyForUser, settingsDomainPath } from "../../lib/settingsIa";
import ConfigDomainSummary from "./ConfigDomainSummary.vue";
import JsonFieldEditor from "./JsonFieldEditor.vue";
import { formatJsonText } from "./jsonFieldFormat";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { Input } from "../ui/input";
import { Textarea } from "../ui/textarea";
import { isDraftKeyDirty, isMaskedFieldKey } from "./configDraft";
import { Button } from "../ui/button";
import { FieldControl, FieldError, FieldRoot } from "reka-ui";
import { FieldDescription, FieldLabel } from "../ui/field";
import { contextPolicySections } from "./contextPolicySections";
import { sourceDisplayFor, sourceTextForKey } from "./configSourceDisplay";

const { t, te } = useI18n();

export interface DomainField {
    key: string;
    label: string;
    type: "text" | "password" | "select" | "number" | "json" | "textarea";
    options?: { label: string; value: string }[];
    /** Upper bound for `number` fields (e.g. systemToolTimeoutS ≤ 30, PLAN-0308 T3.1). */
    max?: number;
    /** Written by the instance layer only (e.g. agent-config.instructions, decision #17). */
    instanceOnly?: boolean;
    /**
     * PLAN-0503: candidates computed at render time from a sibling field's
     * editing value (e.g. defaultModel options filtered by defaultProvider).
     */
    optionsFor?: (dependencyValue: string) => { label: string; value: string }[];
    /** PLAN-0503: sibling field whose editing value feeds `optionsFor`. */
    optionsDependsOn?: string;
    /**
     * PLAN-0503: select keeps out-of-candidate values (drift) and offers a
     * free-text escape, so a directory outage never blocks manual input.
     */
    allowCustom?: boolean;
}

const props = defineProps<{
    domain: string;
    title: string;
    entries: Record<string, string>;
    readonly?: boolean;
    summary?: string;
    schema: DomainField[];
    /** domain key -> env-effective value when an env overlay wins (decision #22). */
    envLocked?: Record<string, string>;
    /** PLAN-0503: optional directory-freshness line (revision / verifiedAt). */
    note?: string;
    /** PLAN-0554: per-key provenance for this layer/domain. */
    meta?: Record<string, ConfigKeyMeta>;
    /** PLAN-0554: current layer, used for inheritance wording. task-253：只剩实例/用户两层。 */
    layer?: ConfigLayer;
    /**
     * task-31：**当前查看者的 user 层原始行**（同一域），只用于在实例层派生「被个人层覆盖」。
     * 不传 = 未加载 —— 面板据此**不画**徽标，而不是画成「没有覆盖」（见 userOverrideActive）。
     */
    userEntries?: Record<string, string>;
    /**
     * task-155：该域的**跨层生效值**（`GET /config/{domain}` 的合并读面），由调用方按域传入。
     * 不传 = 未加载 / 加载失败 —— 面板据此维持原渲染（空），**不画**「未设置」：
     * 「不知道」不能画成「没有生效值」（与本组件 userEntries 同一条纪律）。
     */
    effective?: Record<string, string>;
}>();

interface FieldSection {
    id: string;
    labelKey: string;
    fields: DomainField[];
    openByDefault: boolean;
}

/**
 * task-1022：把平铺字段切成「基础设置 + 三个阈值组」。
 *
 * <p>分组键只看 key 形状（`loop*` / `runMax*` / `*Ceiling`），不另建一份字段清单 ——
 * schema 仍是唯一来源，CP 增删字段时分组自动跟随。非 `agent-config` 域只有「基础设置」
 * 一组且默认展开，页面观感与改前一致。</p>
 */
const fieldSections = computed<FieldSection[]>(() => {
    if (props.domain === "model-config") {
        // task-1405 C3：13 个键平铺时既看不出「这是什么」，也分不清阈值 / 读取上限 / 摘要三类。
        return contextPolicySections(props.schema);
    }
    if (props.domain !== "agent-config") {
        return [
            {
                id: "all",
                labelKey: "settings.configGroupBasic",
                fields: props.schema,
                openByDefault: true,
            },
        ];
    }
    const basic: DomainField[] = [];
    const loop: DomainField[] = [];
    const budget: DomainField[] = [];
    const ceiling: DomainField[] = [];
    for (const field of props.schema) {
        if (field.key.endsWith("Ceiling")) ceiling.push(field);
        else if (field.key.startsWith("loop")) loop.push(field);
        else if (field.key.startsWith("runMax") || field.key.startsWith("delegationMax")) {
            budget.push(field);
        } else basic.push(field);
    }
    return [
        {
            id: "basic",
            labelKey: "settings.configGroupBasic",
            fields: basic,
            openByDefault: true,
        },
        {
            id: "loop",
            labelKey: "settings.configGroupLoop",
            fields: loop,
            openByDefault: false,
        },
        {
            id: "budget",
            labelKey: "settings.configGroupBudget",
            fields: budget,
            openByDefault: false,
        },
        {
            id: "ceiling",
            labelKey: "settings.configGroupCeiling",
            fields: ceiling,
            openByDefault: false,
        },
    ].filter((section) => section.fields.length > 0);
});

const emit = defineEmits<{
    save: [body: Record<string, string>];
    reset: [key: string];
    /**
     * task-190 J1：本域草稿是否含未保存编辑。设置页整页离开守卫的**数据源在这里**，
     * 不在页面层 —— 草稿只存在于本组件（`editing`），页面层臆造第二个 dirty 判据必然与之漂移。
     */
    dirty: [dirty: boolean];
}>();

/**
 * PLAN-0752 / BL-542：只有**实例层**能真正「删掉本层覆盖」。
 *
 * <p>证据：CP 只有 `DELETE /api/v1/config/instance/{domain}/{key}`（`ConfigController.java:350-351`，
 * 原子 `WRITE_INSTANCE_CONTENT`）；user/workspace 层没有删除端点，同款按钮会走
 * `PUT {key: ""}`，而通用写入路径把空串**原样入库**（`ConfigService.java:1374-1405`，只有
 * `model-config`/`embedding` 有空值=删行特例）⇒ 不回退继承，而是把该键钉成空串。</p>
 *
 * <p>因此这是**层的属性**，不由调用方传：传了就能传错（旧实现传的是 `layer !== 'user'`，
 * 于是 workspace 层也显示了假的 ↺）。将来 CP 给非实例层补删除语义时，改这一处即可。</p>
 */
const canDeleteOverride = computed(() => props.layer === "instance");

/**
 * task-225（用户 2026-11-13：「默认都是合拢的，用户还得多次点击」）：域卡**默认展开**，
 * 折叠只保留为用户的显式动作（能力不删，用户仍可收起）。
 *
 * <p>草稿 `editing` 的初始化原先写在 `toggle()` 里（展开那一刻从 `entries` 取一次）；默认展开后
 * 那条路径不再触发，必须改成 `watch(expanded, …, { immediate: true })`，否则首屏输入框全空 ——
 * 那比折叠更糟：看起来像「本域没有配置」。语义与原来一致（每次**展开**时重取一次），只是多了一次
 * 挂载时的初始化。</p>
 */
const expanded = ref(true),
    editing = ref<Record<string, string>>({});

/**
 * 上一次草稿同步所依据的 entries 值 —— 判「这个键有没有未保存编辑」的**基准**。
 * 必须拿它与草稿比，不能拿**新到的** entries 与草稿比：后者会把「服务端刚改了这个键」
 * 误判成「用户改了这个键」，于是永远不同步（正是 task-464 的缺陷形态）。
 */
const syncedEntries = shallowRef<Record<string, string>>({});

function entriesSnapshot(): Record<string, string> {
    const snap: Record<string, string> = {};
    for (const field of props.schema) {
        snap[field.key] = props.entries[field.key] ?? "";
    }
    return snap;
}

function initDraft(): Record<string, string> {
    return entriesSnapshot();
}

watch(
    expanded,
    (open) => {
        if (!open) return;
        editing.value = initDraft();
        syncedEntries.value = entriesSnapshot();
    },
    { immediate: true },
);

/**
 * task-464（D-1317，cp-2 task-462 诊断）：**entries 异步到达/变化时同步草稿**。
 *
 * <p>缺陷：域卡容器是 `v-show`（`SettingsDomainView:373`）⇒ 面板立即挂载，早于 `loadLayerDomains`
 * 取数；草稿只由上面那个 `watch(expanded, {immediate:true})` 初始化一次，挂载那刻 entries 还是空 ⇒
 * 草稿全空串；取数到达后没有 watch entries ⇒ 草稿不重算 ⇒ Select 的 model-value 空 ⇒ trigger 空串
 * ⇒ e2e「手动审批」断言稳定红（fresh goto 确定性复现，不是 flaky）。CP/mock 数据都对，是 UI 渲染缺陷。</p>
 *
 * <p>**只同步没有未保存编辑的键**（task-74 语义）：草稿与 `syncedEntries` 相同 ⇒ 用户没动过 ⇒ 跟服务端走；
 * 不同 ⇒ 用户正在编辑 ⇒ 保留。`handleReset` 的乐观清空因此也不会被随后到达的 entries 复活
 * （清空后草稿 "" 与旧基准不同 ⇒ 判为未保存编辑 ⇒ 保留空串，正是重置要的结果）。</p>
 *
 * <p>**不会造成 task-121 的自持循环**：本 watch 只写本地草稿，不 emit、不取数、不改 `expanded`；
 * 容器仍是 `v-show` + 单调 `layerSettled`（不改回 `v-if`）。watch 源是 `props.entries` 而不是草稿，
 * 所以写草稿不会反过来触发自己。</p>
 */
watch(
    () => props.entries,
    () => {
        if (!expanded.value) return;
        const next = entriesSnapshot();
        const merged: Record<string, string> = { ...editing.value };
        for (const field of props.schema) {
            const key = field.key;
            const dirty = (editing.value[key] ?? "") !== (syncedEntries.value[key] ?? "");
            if (!dirty) merged[key] = next[key];
        }
        editing.value = merged;
        syncedEntries.value = next;
    },
    { deep: true },
);

/**
 * task-190 J1（Lead 2026-11-21「先建聚合 dirty 信号再挂守卫」）：**本域**草稿是否有未保存编辑。
 *
 * <p>这是设置页离开守卫的**唯一** dirty 源：判据与 task-464 的同步基准同源（草稿 vs `syncedEntries`），
 * 不另立「用户动过哪些键」的第二份记录 —— 两份记录必然漂移。</p>
 *
 * <p>保存成功后会自然回落 false：`reloadLayer()` 把 entries 追平草稿 ⇒ 基准也追平 ⇒ 两侧相等。
 * 因此这里**不监听保存事件清标志** —— 保存失败时那样会把未保存改动误报成已保存。</p>
 *
 * <p>锁定 / 只读键用户改不动，两侧恒等，不必在这里额外排除。</p>
 */
const draftDirty = computed(() => {
    for (const field of props.schema) {
        if (isDraftKeyDirty(field, editing.value[field.key], syncedEntries.value[field.key])) {
            return true;
        }
    }
    return false;
});
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
/**
 * task-190：面板卸载时把 dirty 归零 —— 父组件的聚合表按域记录，域卡被切走/移除后残留 true
 * 会让离开守卫永远拦人。导航离开时路由守卫**先于**组件卸载执行，所以这条不会把该拦的离开放过。
 */
onBeforeUnmount(() => emit("dirty", false));

function toggle() {
    expanded.value = !expanded.value;
}

function isLocked(key: string): boolean {
    return (
        (!!props.envLocked && key in props.envLocked) ||
        !!props.meta?.[key]?.locked ||
        !!props.meta?.[key]?.adminLocked
    );
}

/** PLAN-0556: administrator lock (distinct from the deployment env overlay). */
function isAdminLocked(key: string): boolean {
    return !!props.meta?.[key]?.adminLocked && !props.meta?.[key]?.locked;
}

/** PLAN-0554: server-judged writability; absent meta keeps the legacy behaviour. */
function isWritable(key: string): boolean {
    const item = props.meta?.[key];
    return !item || item.writable;
}

/**
 * PLAN-0762 T1.5：字段块改走 `Field` 组件族。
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

/** 控件 id —— `FieldLabel` 的 `for` 指向它，点标签即聚焦控件（PLAN-0762 T1.5）。 */
function controlId(field: DomainField): string {
    return `config-ctl-${props.domain}-${field.key}`;
}

/**
 * PLAN-0752 T3.2「同域内不同键不同层」——逐键层属不是整域一个徽标。
 *
 * 判定来源是 CP 的 `ConfigService`，UI 不复制键清单：
 * - 实例层：`GET /config/{domain}/meta?layer=instance` 的 `overridable` 为 false 就是「只在实例层生效」
 *   （`ConfigService.java:580-583`：`overridable = instanceLayer && !isInstanceOnlyKey(...) && ...`）。
 *   这会同时覆盖「逐键实例专属」（`INSTANCE_ONLY_KEYS` 12 键）与「整域实例专属」
 *   （`INSTANCE_ONLY_DOMAINS` / 非 user/workspace 可写域）。
 * - 非实例层：CP `ConfigService.java:564-566` 直接 `continue`，这些键根本不在 meta 里，所以退回本表单
 *   的 `instanceOnly` 标记（schema 侧与 CP 的 8 个键一一对应）。
 */
function isInstanceOnlyField(field: DomainField): boolean {
    if (props.layer === "instance") {
        const item = props.meta?.[field.key];
        if (item) return item.overridable === false;
        return field.instanceOnly === true;
    }
    return field.instanceOnly === true;
}

/** 非实例层里实例专属键是只读行（PLAN-0752 design §5.1：不隐藏该行，只禁用 + 徽标解释原因）。 */
function isLayerReadonly(field: DomainField): boolean {
    return props.layer !== "instance" && isInstanceOnlyField(field);
}

function isLayerReadonlyKey(key: string): boolean {
    const field = props.schema.find((item) => item.key === key);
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
 * task-23 / P2-6：JSON / textarea 类字段是**多行值**，只读态不能按单行截断。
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
 * task-216 R1：**只读态的 JSON 也按「载入即格式化」显示**。
 *
 * <p>为什么补这一路：格式化此前只发生在 `JsonFieldEditor`（可编辑态）里，而只读分支渲染的是
 * 原文 span（见上条 task-23/P2-6）。于是「整域只读 / 层只读」时单行 JSON 仍是一行长文本 ——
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

/** 来源文案（词表与判定在 configSourceDisplay.ts；这里只留薄包装，调用点不变）。 */
function sourceText(key: string, face: "layer" | "badge" = "layer"): string {
    return sourceTextForKey(props.meta, key, t, face);
}
function sourceDisplay(key: string): { badge: string; hint: string; showBadge: boolean } {
    return sourceDisplayFor(props.meta, key, props.layer, t);
}

function lockedValue(key: string): string {
    const envValue = props.envLocked?.[key] ?? "";
    // PLAN-0556: an admin lock shows the pinned instance value on the instance
    // layer; other layers only know the lock, not the value (the lock table
    // never stores values). Non-instance layers must not pass their own layer
    // entry off as the locked value (PLAN-0560 T2.5).
    const adminValue =
        !envValue && props.layer === "instance" && isAdminLocked(key)
            ? (props.entries?.[key] ?? "")
            : "";
    const value = envValue || adminValue;
    if (value && isPasswordKey(key)) {
        return value.length > 8 ? `${value.substring(0, 3)}****${value.slice(-4)}` : "****";
    }
    return value;
}

/**
 * PLAN-0752 T2.4（task-133）：继承层徽标可点 + 锚点落地。
 *
 * <p>design.md:24 —— 被覆盖的继承层以浅色**可点**文字展示，点击跳到对应层同一条目并**短暂高亮**
 * （锚点 `#<setting-key>`）。「生效层」与「继承层」是两类：只有 `meta.source` 是**另一层**时才可点；
 * 生效层、`env`、`code` 都保持纯文本 —— 它们陈述事实，不是目的地。</p>
 *
 * <p>目标层只有 instance / user：它们是真实路由 `/settings/<layer>/<domain>`。</p>
 *
 * <p>**workspace 不是目标层（task-138 关闭的依据）**：CP `ConfigService.meta()` 只在 `layer=workspace`
 * 视图里加载 workspace 行，`sourceFor()` 因此只在该视图返回 `workspace`（`ConfigService.java:531-533,616-627`），
 * 而那里 workspace 是**生效层**、不该可点 ⇒ 真实世界不存在「继承自 workspace」的徽标。
 * 不要给它补跳转分支：一个永不执行的分支会让后来人以为「用户层能看到工作区覆盖」。</p>
 */
function jumpLayer(key: string): "instance" | "user" | null {
    const item = props.meta?.[key];
    if (!item || !props.layer) return null;
    if (item.source !== "instance" && item.source !== "user") return null;
    return item.source === props.layer ? null : item.source;
}

function jumpToSource(key: string): void {
    const targetLayer = jumpLayer(key);
    if (!targetLayer) return;
    void router.push({
        path: settingsDomainPath(targetLayer, props.domain as ConfigDomain),
        hash: `#${key}`,
    });
}

/**
 * task-31（用户复审「我改了用户层配置，实例层看不出被覆盖」）：**实例层的反向可见性**。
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
    return Object.prototype.hasOwnProperty.call(props.userEntries, key);
}

/** 跳到用户层同一条目（复用 jumpToSource 的锚点 + 高亮机制，不另造一套跳转）。 */
function jumpToUserOverride(key: string): void {
    void router.push({
        path: settingsDomainPath("user", props.domain as ConfigDomain),
        hash: `#${key}`,
    });
}

const route = useRoute();
const router = useRouter();
const anchorHighlight = ref("");
const rowRefs = new Map<string, HTMLElement>();
let highlightTimer: ReturnType<typeof setTimeout> | undefined;

function setRowRef(key: string, el: unknown): void {
    if (el instanceof HTMLElement) rowRefs.set(key, el);
    else rowRefs.delete(key);
}

const anchoredKey = computed(() => {
    const hash = route.hash;
    return hash.startsWith("#") ? decodeURIComponent(hash.slice(1)) : "";
});

/**
 * 等目标行**真的能收焦点**。域页在层配置落定前是 `v-show` 隐藏 + `inert`（task-121/VW-31），
 * 隐藏子树里的 `focus()` 会被浏览器静默忽略 —— 当场聚焦会「高亮出现但焦点留在 body」。
 * 所以这里重试到聚焦成功为止（≤2 s），页面离开或一直不可聚焦就放弃，不假装成功。
 */
async function focusRowWhenReady(row: HTMLElement): Promise<boolean> {
    for (let attempt = 0; attempt < 33; attempt += 1) {
        if (!row.isConnected) return false;
        row.focus({ preventScroll: true });
        if (document.activeElement === row) return true;
        await new Promise((resolve) => setTimeout(resolve, 60));
    }
    return false;
}

/**
 * 锚点落地 = 展开域卡（行只在展开后存在）→ 等到可聚焦 → 滚动 → **聚焦** → 短暂高亮（1.6 s 后撤）。
 * 同页二次跳转靠 watch(route.hash) 生效：只挂 onMounted 会漏掉「已经在本页，再点另一个徽标」。
 */
async function applyAnchor(): Promise<void> {
    const key = anchoredKey.value;
    if (!key || !props.schema.some((field) => field.key === key)) return;
    if (!expanded.value) toggle();
    await nextTick();
    const row = rowRefs.get(key);
    if (!row) return;
    if (!(await focusRowWhenReady(row))) return;
    // jsdom 无布局引擎、没有 scrollIntoView：单测里跳过滚动，但聚焦与高亮照常执行。
    if (typeof row.scrollIntoView === "function") row.scrollIntoView({ block: "center" });
    anchorHighlight.value = key;
    if (highlightTimer) clearTimeout(highlightTimer);
    highlightTimer = setTimeout(() => {
        anchorHighlight.value = "";
    }, 1600);
}

watch(
    () => [route.hash, props.domain] as const,
    () => {
        void applyAnchor();
    },
    { flush: "post" },
);
onMounted(() => {
    void applyAnchor();
});
onBeforeUnmount(() => {
    if (highlightTimer) clearTimeout(highlightTimer);
});

/**
 * 掩码渲染判据。task-190 起实现搬到 `configDraft.isMaskedFieldKey` —— 渲染与 dirty 判定
 * 必须是**同一份**启发式，两处各写一份迟早对不上（渲染掩码而 dirty 判真，或反之）。
 */
const isPasswordKey = isMaskedFieldKey;

/** Sentinel option value that flips a select into free-text mode (PLAN-0503). */
const CUSTOM_OPTION = "__custom__";

const customMode = ref<Record<string, boolean>>({});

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
 * PLAN-0503 I3 / design「目录更新处置矩阵」: any select whose stored value is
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
 * task-155：本层草稿是否「未覆盖」。
 *
 * <p>层读面（`GET /config/{domain}?layer=`）**只返回显式覆盖行**，所以「entries 里没有这个键」
 * 是常态（继承），不等于「这个键没有值」。旧实现把两者都渲染成空 `<SelectValue />`，
 * 用户既看不出继承了什么，也看不出到底有没有配置（task-139 D1 实测 16 个下拉全空白）。</p>
 */
function draftUnset(field: DomainField): boolean {
    return (editing.value[field.key] ?? "") === "";
}

/**
 * task-155：生效值。
 *
 * @returns `undefined` = 调用方没给这个域的合并读面（未加载 / 失败）；`""` = 给了，但该键
 *          确实没有生效值。两者必须分开 —— 前者维持旧渲染，后者才画「未设置」。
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

/** task-1405 C4：`model-config` 叶子键 `defaults.<leaf>`（合并读面已由 flattenEffective 拆好）。 */
function contextLeafOf(field: DomainField): string | null {
    if (props.domain !== "model-config") return null;
    if (!field.key.startsWith("defaults.")) return null;
    return field.key.slice("defaults.".length);
}

/** task-1405 C4：每个键至少一句 tooltip（影响面）。 */
function ctxFieldHint(field: DomainField): string | undefined {
    const leaf = contextLeafOf(field);
    if (!leaf) return undefined;
    const key = `settings.ctxHint.${leaf}`;
    return te(key) ? t(key) : undefined;
}

/** task-1405 C4：留空 = 代码默认（显示值）/ 该键无默认（显式标注）；读面未加载则不画。 */
function defaultPlaceholder(field: DomainField): string | undefined {
    if (!contextLeafOf(field) || !draftUnset(field)) return undefined;
    const effective = effectiveValue(field);
    if (effective === undefined) return undefined;
    if (effective === "") return t("settings.ctxNoDefault");
    return t("settings.ctxDefaultValue", { value: effectiveLabel(field, effective) });
}

/** 控件 tooltip：逐键说明在前，数值上界在后（两者都不是第二份 schema）。 */
function controlTitle(field: DomainField): string | undefined {
    const parts: string[] = [];
    const hint = ctxFieldHint(field);
    if (hint) parts.push(hint);
    if (field.type === "number" && field.max !== undefined) parts.push(`≤ ${field.max}`);
    return parts.length ? parts.join(" · ") : undefined;
}

/**
 * task-155：空草稿时 trigger 的占位文案 —— 继承态的唯一入口（模板只读这一个值）。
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
    const source = sourceText(field.key, "badge");
    if (!source || source === t("settings.configSourceNone")) return label;
    return t("settings.configSelectInherited", { value: label, source });
}

/** task-155：下拉里的「未设置」项 —— 有生效值时写明继承了什么，避免与同名具体值混淆。 */
function unsetOptionLabel(field: DomainField): string {
    const effective = effectiveValue(field);
    if (!effective) return t("settings.notSet");
    return t("settings.configSelectUnsetInherited", { value: effectiveLabel(field, effective) });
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
 * PLAN-0753 M2: per-number-field rule fed to reka FieldRoot. `max` comes from the field
 * schema, so the rule is generated per field and only mounted when the row is editable
 * (locked / read-only / inherited rows skip the rule).
 */
function numberRule(field: DomainField): ((value: unknown) => string | null) | undefined {
    if (field.type !== "number" || field.max === undefined) return undefined;
    const limit = field.max;
    return (value: unknown) => {
        const raw = typeof value === "string" ? value : "";
        if (raw === "") return null;
        const num = Number(raw);
        return Number.isInteger(num) && num >= 1 && num <= limit
            ? null
            : `${field.label} ≤ ${limit}`;
    };
}

function handleSave() {
    const body = Object.fromEntries(
        Object.entries(editing.value).filter(
            ([key, value]) =>
                value !== "" && !isLocked(key) && isWritable(key) && !isLayerReadonlyKey(key),
        ),
    );
    emit("save", body);
}

function handleReset(key: string) {
    // 乐观清空该键草稿：重置 = 删掉本层覆盖（父组件 DELETE 后整层 reload）。
    // 历史缺陷（task-74 B1 浏览器量测）：DELETE 已发出、回读已完成，输入框仍显示 1234 =
    // "点了重置没反应"，因为当时草稿只在展开那一刻初始化、entries 变了不重算。
    // **task-464 起草稿会跟着 entries 同步**（见上面的 watch），但这里仍只清这一个键：
    // 清空后草稿 "" 与同步基准不同 ⇒ 被判为「未保存编辑」⇒ 随后到达的 entries **不会把它复活**，
    // 正是重置要的结果；其它键的未保存编辑同样不受影响。
    editing.value[key] = "";
    emit("reset", key);
}

/** task-310：`<Input type="number">` 上的 `v-model` 会被 Vue 自动转成 number
 *  （`vModelText` 对 `type=number` 恒做 `castToNumber`），而本面板的编辑草稿**必须保持字符串**
 *  —— PLAN-0753 M2 起 save body 里所有值都是字符串，`ConfigDomainPanel.spec.ts` 的 TC8 钉的就是这条。
 *  所以这里手动绑定并显式 `String()`。**别改回 `v-model`**，那会静默把 8192 变成数字。 */
function onNumberDraft(key: string, v: string | number | null | undefined) {
    editing.value[key] = v === null || v === undefined || v === "" ? "" : String(v);
}
</script>

<template>
    <!-- task-190：`data-draft-dirty` 是「本域草稿是否有未保存编辑」的可断言出口（e2e / 单测读它，
         不必去点保存按钮再比 toast）。 -->
    <div
        :data-testid="`config-domain-${domain}`"
        :data-draft-dirty="draftDirty ? 'true' : 'false'"
        class="border rounded-lg mb-2 overflow-hidden"
    >
        <!--
            task-169 / F-10（用户审阅：「折叠卡只有一个远距箭头，页面像没加载」）：
            折叠态把箭头搬到标签**同行**（原先在 1080 px 卡的最右端，离标签 ~1000 px），
            并在标题下补一行**摘要**（有级联摘要显示摘要，没有就显示「展开查看全部设置」），
            让默认态先给内容线索再谈展开。计数徽标数的是**本卡字段数**（H4 行徽标口径）。
        -->
        <!-- H-05：折叠卡的整行标题是原生 <button>（语义本来就对，手搓的是外观与焦点反馈）。
             换 vendor `Button` 后有三处必要覆盖，改之前先读：
             ① `h-auto` —— 基类是 fixed height，这里要让两行内容决定高度；
             ② `whitespace-normal` —— 基类 `whitespace-nowrap` 会把摘要行压成一行，折叠态就看不到截断；
             ③ `items-start` —— 箭头要贴首行，基类 `items-center` 会把它垂直居中到两行中间。 -->
        <Button
            variant="ghost"
            :data-testid="`config-domain-toggle-${domain}`"
            :aria-expanded="expanded"
            class="h-auto w-full items-start justify-start gap-2 whitespace-normal rounded-none border-b border-border/60 px-4 py-2.5 text-left text-sm font-medium hover:bg-muted/50"
            @click="toggle"
        >
            <!--
                task-138：展开箭头原为 `text-muted-foreground`。**同一个 class 在两种状态下读数不同**，
                因为 vendor ghost Button 的 `aria-expanded:bg-muted` 把展开态的表头条染成 --muted：
                展开态（实测底 = --muted 232）浅 **4.286 < 4.5**；折叠态（实测底 243）浅 4.732 合格。
                即「名义 token 值 ≠ 实际合成值」—— 不能拿 muted-foreground 的字面值（或假定的 255 底）判。
                修法用 task-86 已立的用法侧先例（`ScheduledTasksView` 的 bg-muted 徽标）：换
                `text-foreground/60` ⇒ 展开态实测浅 **4.903** / 深 6.144（达标）；折叠态 4.732 → 5.098
                （本来就达标，改后仍达标，浅侧字色 108 → 103，肉眼几乎无差）。
                可点态/禁用态：箭头在 `config-domain-toggle-*` 原生 button 内、disabled=false ⇒ 可点态 ⇒ 4.5 族。
            -->
            <span class="mt-0.5 shrink-0 text-foreground/60" aria-hidden="true">{{
                expanded ? "▾" : "▸"
            }}</span>
            <span class="min-w-0 flex-1">
                <span class="flex items-center gap-2">
                    <span class="truncate">{{ title }}</span>
                    <span
                        v-if="!expanded && schema.length > 0"
                        :data-testid="`config-domain-field-count-${domain}`"
                        class="shrink-0 rounded border border-border px-1.5 py-0.5 text-[11px] leading-none font-normal text-muted-foreground"
                    >
                        {{ t("settings.configCardFieldCount", { count: schema.length }) }}
                    </span>
                </span>
                <span
                    v-if="!expanded"
                    :data-testid="`config-domain-preview-${domain}`"
                    class="mt-0.5 block truncate text-xs font-normal text-muted-foreground"
                >
                    {{ summary || t("settings.configCardExpandHint") }}
                </span>
            </span>
        </Button>
        <!-- PLAN-0752 T3.5：域级摘要行（数字来自 CP meta，UI 不自己算） -->
        <ConfigDomainSummary
            v-if="layer && meta && Object.keys(meta).length > 0"
            :domain="domain"
            :layer="layer"
            :meta="meta"
        />
        <div v-if="expanded" class="px-4 pb-3 space-y-2">
            <p
                v-if="note"
                :data-testid="`config-domain-note-${domain}`"
                class="text-xs text-muted-foreground"
            >
                {{ note }}
            </p>
            <!-- task-1405 C3：上下文策略的组说明（触发条件 + 影响面），放在分组之前。 -->
            <p
                v-if="domain === 'model-config'"
                :data-testid="`config-domain-context-intro-${domain}`"
                class="border-l-2 border-border pl-2.5 text-xs leading-5 text-muted-foreground"
            >
                {{ t("settings.ctxGroupIntro") }}
            </p>
            <!--
                task-1022：运行时阈值分组折叠。

                `agent-config` 有 20+ 个阈值（循环保护 / 运行预算 / 硬上限），平铺时
                「（未设置）」「代码默认」「仅实例层」重复占满首屏。这里按**展示语义**分组，
                默认只展开「基础设置」；三个阈值组默认收起。分组只影响渲染，字段、顺序与
                读写语义不变（同一个 schema 数组，只是切片）。

                用 `<details>` 而不是 `v-if`：折叠态字段仍在 DOM 里 —— 依赖「字段存在」的
                既有单测继续有效，锚点跳转/清空覆盖等按 key 找行的逻辑也不用改。
            -->
            <template v-for="section in fieldSections" :key="section.id">
                <details
                    class="rounded-md border"
                    :open="section.openByDefault"
                    :data-testid="`config-group-${domain}-${section.id}`"
                >
                    <summary
                        class="cursor-pointer select-none px-2.5 py-2 text-xs font-medium text-foreground/70 hover:bg-muted/40"
                    >
                        {{ t(section.labelKey) }} ·
                        {{ t("settings.configGroupCount", { count: section.fields.length }) }}
                    </summary>
                    <div class="space-y-2 border-t border-border/60 p-2.5">
                        <div
                            v-for="field in section.fields"
                            :key="field.key"
                            :ref="(el) => setRowRef(field.key, el)"
                            :data-testid="`config-field-${domain}-${field.key}`"
                            :tabindex="-1"
                            class="flex min-w-0 items-center gap-2 outline-none"
                            :class="
                                anchorHighlight === field.key
                                    ? 'rounded ring-2 ring-primary ring-offset-1 ring-offset-background'
                                    : ''
                            "
                        >
                            <div class="min-w-0 w-1/3 text-foreground">
                                <FieldLabel
                                    :for="hasControl(field) ? controlId(field) : undefined"
                                    class="flex items-center gap-1 text-xs font-normal text-foreground"
                                >
                                    <span class="block truncate" :title="ctxFieldHint(field)">{{
                                        field.label
                                    }}</span>
                                    <span
                                        v-if="isInstanceOnlyField(field)"
                                        :data-testid="`config-key-layer-badge-${domain}-${field.key}`"
                                        class="shrink-0 rounded border border-border px-1 py-0.5 text-xs tracking-wide text-muted-foreground"
                                        :title="t('settings.configKeyInstanceOnlyHint')"
                                        :aria-label="t('settings.configKeyInstanceOnlyHint')"
                                        >{{ t("settings.configKeyInstanceOnlyBadge") }}</span
                                    >
                                </FieldLabel>
                                <FieldDescription
                                    v-if="meta?.[field.key]"
                                    :data-testid="`config-source-${domain}-${field.key}`"
                                    class="mt-0.5 flex flex-wrap items-center gap-1 text-xs text-muted-foreground"
                                >
                                    <!-- T2.4：继承层可点（跳到目标层同一条目并聚焦）；生效层保持纯文本 -->
                                    <!-- task-251 / D-1043 B（verify 实读 design.md:105 后裁定 ⓐ）：
                             badge + 继承说明**必须并存**；缺陷对象只是「两半说同一个层名」。
                             ⇒ 继承行 badge = 来源类型短语（实例默认/工作区覆盖/代码默认），
                             hint = 「继承自上层」（不复述源名）。判定唯一出处 = sourceDisplay()（D-1046）。 -->
                                    <template v-if="sourceDisplay(field.key).showBadge">
                                        <button
                                            v-if="jumpLayer(field.key)"
                                            type="button"
                                            :data-testid="`config-source-jump-${domain}-${field.key}`"
                                            :aria-label="
                                                sourceDisplay(field.key).hint ||
                                                sourceDisplay(field.key).badge
                                            "
                                            class="shrink-0 rounded border border-border px-1 py-0.5 underline decoration-dotted underline-offset-2 hover:bg-muted focus-visible:ring-2 focus-visible:ring-primary"
                                            @click="jumpToSource(field.key)"
                                        >
                                            {{ sourceDisplay(field.key).badge }}
                                        </button>
                                        <span
                                            v-else
                                            class="shrink-0 rounded border border-border px-1 py-0.5"
                                            :aria-label="sourceDisplay(field.key).badge"
                                        >
                                            {{ sourceDisplay(field.key).badge }}
                                        </span>
                                    </template>
                                    <!-- task-31：实例层「被个人层覆盖」——点它跳到用户层同一条目（复用锚点 + 高亮）。
                             只在「本层 = instance 且 user 层对同键有显式行」时出现；user 层未加载时不画，
                             避免把"不知道"画成"没有覆盖"。文案用层名（个人覆盖），不写"被 N 个用户覆盖"。 -->
                                    <button
                                        v-if="userOverrideActive(field.key)"
                                        type="button"
                                        :data-testid="`config-user-override-${domain}-${field.key}`"
                                        :aria-label="t('settings.configSourceUser')"
                                        :title="t('settings.configSourceUser')"
                                        class="shrink-0 rounded border border-border px-1 py-0.5 underline decoration-dotted underline-offset-2 hover:bg-muted focus-visible:ring-2 focus-visible:ring-primary"
                                        @click="jumpToUserOverride(field.key)"
                                    >
                                        {{ t("settings.configSourceUserOverride") }}
                                    </button>
                                    <span
                                        v-if="sourceDisplay(field.key).hint"
                                        class="min-w-0 truncate"
                                    >
                                        {{ sourceDisplay(field.key).hint }}
                                    </span>
                                </FieldDescription>
                            </div>

                            <template v-if="isLocked(field.key)">
                                <span
                                    :data-testid="`config-env-lock-${domain}-${field.key}`"
                                    class="min-w-0 flex-1 truncate px-2 py-1 text-sm border rounded bg-muted text-foreground"
                                    :title="t('settings.envLockedHint')"
                                    :aria-label="t('settings.configSourceEnv')"
                                >
                                    {{
                                        lockedValue(field.key) ||
                                        (isAdminLocked(field.key)
                                            ? t("settings.adminLockValueAtInstance")
                                            : t("settings.empty"))
                                    }}
                                </span>
                                <span
                                    class="text-xs tracking-wide px-1.5 py-0.5 rounded border"
                                    :class="
                                        isAdminLocked(field.key)
                                            ? 'border-rose-500/60 text-rose-600'
                                            : 'border-amber-500/60 text-amber-600'
                                    "
                                    :title="
                                        isAdminLocked(field.key)
                                            ? t('settings.adminLockReason', {
                                                  reason: meta?.[field.key]?.lockReason ?? '',
                                              })
                                            : t('settings.envLockedHint')
                                    "
                                    :data-testid="
                                        isAdminLocked(field.key)
                                            ? `config-admin-lock-${domain}-${field.key}`
                                            : `config-env-lock-chip-${domain}-${field.key}`
                                    "
                                    >{{
                                        isAdminLocked(field.key)
                                            ? t("settings.adminLockedBadge")
                                            : "env"
                                    }}</span
                                >
                            </template>

                            <template v-else-if="!readonly && field.type === 'select'">
                                <!-- task-310：形态回落 vendor `Input` 默认（h-8 / rounded-lg / px-2.5 py-1 / bg-transparent），
                         只保留描边覆盖 —— `--input` 在 5 调色板里 9/10 格不达 WCAG 1.4.11 的 3:1，
                         实测见 evidence/2026-11-13-config-domain-selects/README.md §3。 -->
                                <Input
                                    v-if="field.allowCustom && customMode[field.key]"
                                    v-model="editing[field.key]"
                                    :id="controlId(field)"
                                    :data-testid="`config-custom-${domain}-${field.key}`"
                                    :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                    class="min-w-0 flex-1"
                                    :placeholder="t('settings.customPlaceholder')"
                                    :title="controlTitle(field)"
                                />
                                <Select
                                    v-else
                                    :model-value="editing[field.key] ?? ''"
                                    :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                    @update:model-value="
                                        (value) =>
                                            onSelectChange(
                                                field,
                                                value === '__unset__' ? '' : String(value ?? ''),
                                            )
                                    "
                                >
                                    <SelectTrigger
                                        :id="controlId(field)"
                                        :data-testid="`config-select-${domain}-${field.key}`"
                                        class="min-w-0 flex-1"
                                        :title="controlTitle(field)"
                                    >
                                        <SelectValue :placeholder="selectPlaceholder(field)" />
                                    </SelectTrigger>
                                    <SelectContent>
                                        <SelectItem v-if="field.allowCustom" value="__unset__">{{
                                            unsetOptionLabel(field)
                                        }}</SelectItem>
                                        <SelectItem
                                            v-if="isDrifted(field) && editing[field.key] !== ''"
                                            :value="editing[field.key]"
                                        >
                                            {{
                                                t("settings.driftedOption", {
                                                    value: editing[field.key],
                                                })
                                            }}
                                        </SelectItem>
                                        <SelectItem
                                            v-for="opt in fieldCandidates(field).filter(
                                                (candidate) => candidate.value !== '',
                                            )"
                                            :key="opt.value"
                                            :value="opt.value"
                                        >
                                            {{ opt.label }}
                                        </SelectItem>
                                        <SelectItem v-if="field.allowCustom" :value="CUSTOM_OPTION">
                                            {{ t("settings.customOption") }}
                                        </SelectItem>
                                    </SelectContent>
                                </Select>
                            </template>

                            <JsonFieldEditor
                                v-else-if="!readonly && field.type === 'json'"
                                v-model="editing[field.key]"
                                :control-id="controlId(field)"
                                :test-id="`config-json-${domain}-${field.key}`"
                                :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                            />

                            <Textarea
                                v-else-if="!readonly && field.type === 'textarea'"
                                v-model="editing[field.key]"
                                rows="3"
                                :id="controlId(field)"
                                :data-testid="`config-textarea-${domain}-${field.key}`"
                                :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                class="min-w-0 flex-1"
                                :placeholder="defaultPlaceholder(field)"
                                :title="controlTitle(field)"
                            />

                            <FieldRoot
                                v-else-if="!readonly && field.type === 'number'"
                                :name="`config-number-${domain}-${field.key}`"
                                class="contents"
                                :validate="numberRule(field)"
                                :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                validation-mode="onChange"
                            >
                                <!-- as-child + vendor `Input`：FieldControl 的校验监听经 mergeProps 落到 input 上，
                         样式则整体回落 vendor 默认（不再逐个 pixel 手写）。 -->
                                <FieldControl as-child>
                                    <Input
                                        :model-value="editing[field.key]"
                                        :id="controlId(field)"
                                        :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                        class="min-w-0 flex-1"
                                        type="number"
                                        @update:model-value="(v) => onNumberDraft(field.key, v)"
                                        :max="field.max"
                                        :placeholder="defaultPlaceholder(field)"
                                        :title="controlTitle(field)"
                                        :data-testid="`config-number-${domain}-${field.key}`"
                                    />
                                </FieldControl>
                                <FieldError
                                    class="shrink-0 text-xs text-destructive"
                                    :data-testid="`config-number-error-${domain}-${field.key}`"
                                />
                            </FieldRoot>
                            <Input
                                v-else-if="!readonly"
                                v-model="editing[field.key]"
                                :id="controlId(field)"
                                :data-testid="`config-text-${domain}-${field.key}`"
                                :disabled="!isWritable(field.key) || isLayerReadonly(field)"
                                class="min-w-0 flex-1"
                                :type="field.type === 'password' ? 'password' : 'text'"
                                :placeholder="defaultPlaceholder(field)"
                                :title="controlTitle(field)"
                            />

                            <!-- task-23 / P2-6：多行值（JSON/textarea）的只读取值不再单行截断；其余类型保持 truncate。 -->
                            <span
                                v-else
                                class="min-w-0 flex-1 text-sm"
                                :class="
                                    isMultilineValueField(field)
                                        ? 'whitespace-pre-wrap break-all max-h-24 overflow-y-auto'
                                        : 'truncate'
                                "
                            >
                                {{
                                    field.type === "password"
                                        ? editing[field.key]
                                            ? editing[field.key].substring(0, 3) +
                                              "****" +
                                              editing[field.key].slice(-4)
                                            : t("settings.notSet")
                                        : readonlyValueText(field) || t("settings.empty")
                                }}
                            </span>

                            <span
                                v-if="isDrifted(field)"
                                :data-testid="`config-drift-${domain}-${field.key}`"
                                class="shrink-0 text-xs tracking-wide px-1.5 py-0.5 rounded border border-amber-500/60 text-amber-600"
                                :title="t('settings.driftedHint')"
                                >{{ t("settings.driftedBadge") }}</span
                            >
                            <!-- 漂移清理与 ↺ 调的是同一个 handler（父层对非实例层发 PUT {key:""}），
                     所以同样只在能真正删覆盖的实例层出现；徽标保留，用户仍看得到「值不在候选集」，
                     逃生路径是直接选一个合法值再保存。 -->
                            <Button
                                v-if="
                                    canDeleteOverride &&
                                    isDrifted(field) &&
                                    !fieldReadonly(field) &&
                                    !isLocked(field.key)
                                "
                                variant="ghost"
                                size="xs"
                                class="h-auto shrink-0 border-0 px-1 text-xs font-normal text-muted-foreground hover:text-foreground"
                                :data-testid="`config-drift-clear-${domain}-${field.key}`"
                                :title="t('settings.driftedClear')"
                                @click="handleReset(field.key)"
                            >
                                {{ t("settings.driftedClear") }}
                            </Button>
                            <Button
                                v-if="
                                    field.allowCustom &&
                                    customMode[field.key] &&
                                    !fieldReadonly(field)
                                "
                                variant="ghost"
                                size="xs"
                                class="h-auto shrink-0 border-0 px-1 text-xs font-normal text-muted-foreground hover:text-foreground"
                                :data-testid="`config-custom-exit-${domain}-${field.key}`"
                                @click="exitCustomMode(field)"
                            >
                                {{ t("settings.customBack") }}
                            </Button>

                            <Button
                                v-if="
                                    canDeleteOverride &&
                                    !fieldReadonly(field) &&
                                    !isLocked(field.key) &&
                                    isWritable(field.key)
                                "
                                variant="ghost"
                                size="xs"
                                class="h-auto border-0 px-1 text-xs font-normal text-muted-foreground hover:text-foreground"
                                :data-testid="`config-reset-${domain}-${field.key}`"
                                :title="t('settings.resetToDefault')"
                                :aria-label="t('settings.resetToDefault')"
                                @click="handleReset(field.key)"
                            >
                                ↺
                            </Button>
                        </div>
                    </div>
                </details>
            </template>
            <slot name="subsections" />
            <div v-if="!readonly" class="flex justify-end pt-1">
                <!-- H-05：手搓 primary 按钮换 vendor `Button`；`xs` 只贴住原形状，不改视觉重量。 -->
                <!--
                    task-10 / batch-3（触控）：`size="xs"` = h-6，3.5px 栅格时代是 **21px**
                    （`--spacing` 3.5px × 6 步），低于 WCAG 2.2 SC 2.5.8 的 24×24（ui-2 rect 表当时
                    实测 `config-save-model-config` = 47×21）。4px 栅格现值 h-6 = **24px**，
                    恰好压在下限上（零余量）。只顶命中盒、**不动 `size` 档位**（改档位会连带一串
                    按钮的形状）；带余量的 24 档在 4px 步进下 = 7 步 ⇒ `min-h-7` = **28px**
                    （`min-h-6` 只有 24，不算富余档）。
                -->
                <Button
                    size="xs"
                    class="min-h-7 px-3"
                    :data-testid="`config-save-${domain}`"
                    :disabled="
                        !schema.some((field) => isWritable(field.key) && !isLocked(field.key))
                    "
                    @click="handleSave"
                >
                    {{ t("common.save") }}
                </Button>
            </div>
        </div>
    </div>
</template>
