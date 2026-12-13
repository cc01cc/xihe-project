<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import type { ConfigKeyMeta, ConfigLayer } from "../../stores/config";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import JsonFieldEditor from "./JsonFieldEditor.vue";
import DefaultParticipantsEditor from "./DefaultParticipantsEditor.vue";
import { withDefaultParticipantsField } from "./defaultParticipantsField";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { Input } from "../ui/input";
import { Textarea } from "../ui/textarea";
import { isDraftKeyDirty } from "./configDraft";
import { Button } from "../ui/button";
import { FieldControl, FieldError, FieldRoot } from "reka-ui";
import { FieldDescription, FieldLabel } from "../ui/field";
import { contextPolicySections } from "./contextPolicySections";
import ConfigFieldHint from "./ConfigFieldHint.vue";
import { CUSTOM_OPTION, useConfigDomainFieldRules } from "./useConfigDomainFieldRules";

const { t, te } = useI18n();

export interface DomainField {
    key: string;
    label: string;
    type: "text" | "password" | "select" | "number" | "json" | "textarea" | "participants";
    options?: { label: string; value: string }[];
    /** Written by the instance layer only (e.g. agent-config.instructions, decision #17). */
    instanceOnly?: boolean;
    /** candidates from a sibling field's editing value. */
    optionsFor?: (dependencyValue: string) => { label: string; value: string }[];
    /** sibling field whose editing value feeds `optionsFor`. */
    optionsDependsOn?: string;
    /**
     * The select keeps out-of-candidate values (drift) and offers a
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
    /** optional directory-freshness line (revision / verifiedAt). */
    note?: string;
    /** per-key provenance for this layer/domain. */
    meta?: Record<string, ConfigKeyMeta>;
    /**
     * 服务端拒绝消息，按字段键原样摆放（不解析边界、不推算范围）。
     * 只在保存失败后由调用方回填；成功/再次保存时清空。
     */
    serverErrors?: Record<string, string>;
    /** current layer, used for inheritance wording. ：只剩实例/用户两层。 */
    layer?: ConfigLayer;
    /**
     * **当前查看者的 user 层原始行**（同一域），只用于在实例层派生「被个人层覆盖」。
     * 不传 = 未加载 —— 面板据此**不画**徽标，而不是画成「没有覆盖」（见 userOverrideActive）。
     */
    userEntries?: Record<string, string>;
    /**
     * 该域的**跨层生效值**（`GET /config/{domain}` 的合并读面），由调用方按域传入。
     * 不传 = 未加载 / 加载失败 —— 面板据此维持原渲染（空），**不画**「未设置」：
     * 「不知道」不能画成「没有生效值」（与本组件 userEntries 同一条纪律）。
     */
    effective?: Record<string, string>;
}>();

const panelSchema = computed<DomainField[]>(() =>
    withDefaultParticipantsField(
        props.domain,
        props.schema,
        t("settings.configKeyDefaultParticipants"),
    ),
);

interface FieldSection {
    id: string;
    labelKey: string;
    fields: DomainField[];
    openByDefault: boolean;
}

/**
 * 把平铺字段切成「基础设置 + 三个阈值组」。
 *
 * <p>分组键只看 key 形状（`loop*` / `runMax*` / `*Ceiling`），不另建一份字段清单 ——
 * schema 仍是唯一来源，CP 增删字段时分组自动跟随。非 `agent-config` 域只有「基础设置」
 * 一组且默认展开，页面观感与改前一致。</p>
 */
const fieldSections = computed<FieldSection[]>(() => {
    if (props.domain === "model-config") {
        // 13 个键平铺时既看不出「这是什么」，也分不清阈值 / 读取上限 / 摘要三类。
        return contextPolicySections(props.schema);
    }
    if (props.domain !== "agent-config") {
        return [
            {
                id: "all",
                labelKey: "settings.configGroupBasic",
                fields: panelSchema.value,
                openByDefault: true,
            },
        ];
    }
    const basic: DomainField[] = [];
    const loop: DomainField[] = [];
    const budget: DomainField[] = [];
    const ceiling: DomainField[] = [];
    for (const field of panelSchema.value) {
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
     * 本域草稿是否含未保存编辑。设置页整页离开守卫的**数据源在这里**，
     * 不在页面层 —— 草稿只存在于本组件（`editing`），页面层臆造第二个 dirty 判据必然与之漂移。
     */
    dirty: [dirty: boolean];
}>();

/** Only the instance layer has a config DELETE endpoint; lower layers must not show ↺. */
const canDeleteOverride = computed(() => props.layer === "instance");

/** Domain cards default expanded; collapse stays an explicit user action . */
const expanded = ref(true),
    editing = ref<Record<string, string>>({});

/**
 * 上一次草稿同步所依据的 entries 值 —— 判「这个键有没有未保存编辑」的**基准**。
 * 必须拿它与草稿比，不能拿**新到的** entries 与草稿比：后者会把「服务端刚改了这个键」
 * 误判成「用户改了这个键」，于是永远不同步。
 */
const syncedEntries = shallowRef<Record<string, string>>({});

function entriesSnapshot(): Record<string, string> {
    const snap: Record<string, string> = {};
    for (const field of panelSchema.value) {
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
 * **entries 异步到达/变化时同步草稿**。
 *
 * <p>缺陷：域卡容器是 `v-show`（`SettingsDomainView:373`）⇒ 面板立即挂载，早于 `loadLayerDomains`
 * 取数；草稿只由上面那个 `watch(expanded, {immediate:true})` 初始化一次，挂载那刻 entries 还是空 ⇒
 * 草稿全空串；取数到达后没有 watch entries ⇒ 草稿不重算 ⇒ Select 的 model-value 空 ⇒ trigger 空串
 * ⇒ e2e「手动审批」断言稳定红（fresh goto 确定性复现，不是 flaky）。CP/mock 数据都对，是 UI 渲染缺陷。</p>
 *
 * <p>**只同步没有未保存编辑的键**：草稿与 `syncedEntries` 相同 ⇒ 用户没动过 ⇒ 跟服务端走；
 * 不同 ⇒ 用户正在编辑 ⇒ 保留。`handleReset` 的乐观清空因此也不会被随后到达的 entries 复活
 * （清空后草稿 "" 与旧基准不同 ⇒ 判为未保存编辑 ⇒ 保留空串，正是重置要的结果）。</p>
 *
 * <p>**不会造成 的自持循环**：本 watch 只写本地草稿，不 emit、不取数、不改 `expanded`；
 * 容器仍是 `v-show` + 单调 `layerSettled`（不改回 `v-if`）。watch 源是 `props.entries` 而不是草稿，
 * 所以写草稿不会反过来触发自己。</p>
 */
watch(
    () => props.entries,
    () => {
        if (!expanded.value) return;
        const next = entriesSnapshot();
        const merged: Record<string, string> = { ...editing.value };
        for (const field of panelSchema.value) {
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
 *  J1（Lead 2026-11-21「先建聚合 dirty 信号再挂守卫」）：**本域**草稿是否有未保存编辑。
 *
 * <p>这是设置页离开守卫的**唯一** dirty 源：判据与同步基准同源（草稿 vs `syncedEntries`），
 * 不另立「用户动过哪些键」的第二份记录 —— 两份记录必然漂移。</p>
 *
 * <p>保存成功后会自然回落 false：`reloadLayer` 把 entries 追平草稿 ⇒ 基准也追平 ⇒ 两侧相等。
 * 因此这里**不监听保存事件清标志** —— 保存失败时那样会把未保存改动误报成已保存。</p>
 *
 * <p>锁定 / 只读键用户改不动，两侧恒等，不必在这里额外排除。</p>
 */
const draftDirty = computed(() => {
    for (const field of panelSchema.value) {
        if (isDraftKeyDirty(field, editing.value[field.key], syncedEntries.value[field.key])) {
            return true;
        }
    }
    return false;
});
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
/**
 * 面板卸载时把 dirty 归零 —— 父组件的聚合表按域记录，域卡被切走/移除后残留 true
 * 会让离开守卫永远拦人。导航离开时路由守卫**先于**组件卸载执行，所以这条不会把该拦的离开放过。
 */
onBeforeUnmount(() => emit("dirty", false));

function toggle() {
    expanded.value = !expanded.value;
}

const route = useRoute();
const router = useRouter();

/** 逐行语义判定与控件辅助在 `useConfigDomainFieldRules`（判据与注释随实现搬家）。 */
const {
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
    ctxFieldHint,
    defaultPlaceholder,
    controlTitle,
    selectPlaceholder,
    unsetOptionLabel,
    onSelectChange,
    exitCustomMode,
    serverErrorFor,
    onNumberDraft,
} = useConfigDomainFieldRules({ props, t, te, editing, panelSchema, router });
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
 * 等目标行**真的能收焦点**。域页在层配置落定前是 `v-show` 隐藏 + `inert`，
 * 隐藏子树里的 `focus` 会被浏览器静默忽略 —— 当场聚焦会「高亮出现但焦点留在 body」。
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
    if (!key || !panelSchema.value.some((field) => field.key === key)) return;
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
    // 历史缺陷：DELETE 已发出、回读已完成，输入框仍显示 1234 =
    // "点了重置没反应"，因为当时草稿只在展开那一刻初始化、entries 变了不重算。
    // **草稿会跟着 entries 同步**（见上面的 watch），但这里仍只清这一个键：
    // 清空后草稿 "" 与同步基准不同 ⇒ 被判为「未保存编辑」⇒ 随后到达的 entries **不会把它复活**，
    // 正是重置要的结果；其它键的未保存编辑同样不受影响。
    editing.value[key] = "";
    emit("reset", key);
}
</script>

<template>
    <!-- `data-draft-dirty` 是「本域草稿是否有未保存编辑」的可断言出口（e2e / 单测读它，
         不必去点保存按钮再比 toast）。 -->
    <SettingsSectionCard
        v-model:open="expanded"
        :title="title"
        :description="!expanded ? summary || t('settings.configCardExpandHint') : undefined"
        collapsible
        :toggle-test-id="`config-domain-toggle-${domain}`"
        :title-test-id="`config-domain-title-${domain}`"
        :data-testid="`config-domain-${domain}`"
        :data-draft-dirty="draftDirty ? 'true' : 'false'"
        body-class="space-y-2"
    >
        <template #title-extra>
            <span
                v-if="!expanded && panelSchema.length > 0"
                :data-testid="`config-domain-field-count-${domain}`"
                class="shrink-0 rounded border border-border px-1.5 py-0.5 text-xs leading-none font-normal text-muted-foreground"
            >
                {{ t("settings.configCardFieldCount", { count: panelSchema.length }) }}
            </span>
        </template>
        <p
            v-if="note"
            :data-testid="`config-domain-note-${domain}`"
            class="text-xs text-muted-foreground"
        >
            {{ note }}
        </p>
        <!-- 上下文策略的组说明（触发条件 + 影响面），放在分组之前。 -->
        <p
            v-if="domain === 'model-config'"
            :data-testid="`config-domain-context-intro-${domain}`"
            class="border-l-2 border-border pl-2.5 text-xs leading-5 text-muted-foreground"
        >
            {{ t("settings.ctxGroupIntro") }}
        </p>
        <!--
                运行时阈值分组折叠。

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
                    class="cursor-pointer select-none bg-muted/40 px-2.5 py-2 text-xs font-medium text-foreground/70 hover:bg-muted/60"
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
                                v-if="sourceDisplay(field).showBadge"
                                :data-testid="`config-source-${domain}-${field.key}`"
                                class="mt-0.5 flex flex-wrap items-center gap-1 text-xs text-muted-foreground"
                            >
                                <!-- 继承层可点（跳到目标层同一条目并聚焦）；生效层保持纯文本 -->
                                <!--  B（verify 实读 design.md:105 后裁定 ⓐ）：
                             badge + 继承说明**必须并存**；缺陷对象只是「两半说同一个层名」。
                             ⇒ 继承行 badge = 来源类型短语（实例默认/工作区覆盖/代码默认），
                             hint = 「继承自上层」（不复述源名）。判定唯一出处 = sourceDisplay。 -->
                                <template v-if="sourceDisplay(field).showBadge">
                                    <button
                                        v-if="jumpLayer(field)"
                                        type="button"
                                        :data-testid="`config-source-jump-${domain}-${field.key}`"
                                        :aria-label="
                                            sourceDisplay(field).hint || sourceDisplay(field).badge
                                        "
                                        class="shrink-0 rounded border border-border px-1 py-0.5 underline decoration-dotted underline-offset-2 hover:bg-muted focus-visible:ring-2 focus-visible:ring-primary"
                                        @click="jumpToSource(field)"
                                    >
                                        {{ sourceDisplay(field).badge }}
                                    </button>
                                    <span
                                        v-else
                                        class="shrink-0 rounded border border-border px-1 py-0.5"
                                        :aria-label="sourceDisplay(field).badge"
                                    >
                                        {{ sourceDisplay(field).badge }}
                                    </span>
                                </template>
                                <!-- 实例层「被个人层覆盖」——点它跳到用户层同一条目（复用锚点 + 高亮）。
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
                                <span v-if="sourceDisplay(field).hint" class="min-w-0 truncate">
                                    {{ sourceDisplay(field).hint }}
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

                        <DefaultParticipantsEditor
                            v-else-if="field.type === 'participants'"
                            v-model="editing[field.key]"
                            :control-id="controlId(field)"
                            :disabled="fieldReadonly(field) || !isWritable(field.key)"
                            :test-id="`config-participants-${domain}-${field.key}`"
                        />

                        <template v-else-if="!readonly && field.type === 'select'">
                            <!-- 形态回落 vendor `Input` 默认（h-8 / rounded-lg / px-2.5 py-1 / bg-transparent），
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
                            :disabled="!isWritable(field.key) || isLayerReadonly(field)"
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
                                    :placeholder="defaultPlaceholder(field)"
                                    :title="controlTitle(field)"
                                    :data-testid="`config-number-${domain}-${field.key}`"
                                />
                            </FieldControl>
                            <FieldError
                                class="shrink-0 text-xs text-destructive"
                                :data-testid="`config-number-error-${domain}-${field.key}`"
                            />
                            <ConfigFieldHint
                                :error="serverErrorFor(field.key)"
                                :range="sourceDisplay(field).range"
                                :test-id-base="`${domain}-${field.key}`"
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

                        <!-- P2-6：多行值（JSON/textarea）的只读取值不再单行截断；其余类型保持 truncate。 -->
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
                                field.allowCustom && customMode[field.key] && !fieldReadonly(field)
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
                    batch-3（触控）：`size="xs"` = h-6，3.5px 栅格时代是 **21px**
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
                    !panelSchema.some((field) => isWritable(field.key) && !isLocked(field.key))
                "
                @click="handleSave"
            >
                {{ t("common.save") }}
            </Button>
        </div>
    </SettingsSectionCard>
</template>
