<script setup lang="ts">
/**
 * task-286 —— JSON 字段编辑器：**加载即格式化 + 语法高亮**（判据 ①③）。
 *
 * 选型：**CodeMirror 6**。不是新引入 —— 本包已在生产用 CM6
 * （`composables/useCodeMirror.ts` + `cmTheme.ts` token 主题 + `CodeEditor.vue` /
 * `MarkdownEditor.vue`），此处只补同族唯一缺的 `@codemirror/lang-json`（6.0.2，MIT）。
 * 逐项对比与「开放性/可替换性」见 `docs/QaJsonEditorSelection.md`。
 *
 * 判据分工（关键）：
 * - **格式化决策在纯函数 `jsonFieldFormat.ts` 里**，可被单测逐字节钉住（判据 ②④）；
 * - **本组件只负责渲染与事件接线**，不含任何「怎么算合法 JSON」的判断。
 *   这样「非法原文不被改写」不是靠组件实现者的自觉，而是被 24 条单测锁住的。
 *
 * 「加载即格式化」的**时机**（易错点）：不是在 `onMounted` 里做。
 * `ConfigDomainPanel` 的草稿 `editing` 由 `watch(expanded, {immediate:true})` 初始化，
 * 而层数据是异步到达的 —— 挂载瞬间 `modelValue` 往往是 `""`（BL-625 已登记：
 * `ConfigDomainPanel` 无 `watch(props.entries)`，且父级用 `v-show` 保持挂载）。
 * 所以在 `onMounted` 格式化只会格式化一个空串。正确判据是**拿到外部新值的那一刻**
 * 格式化（含只读/内置模板），用户自己敲键的回灌不重排（否则每敲一个字符都被重排 + 报错刷屏）。
 */
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { EditorView, keymap, lineNumbers } from "@codemirror/view";
import { defaultKeymap, history, historyKeymap } from "@codemirror/commands";
import { json } from "@codemirror/lang-json";
import { useCodeMirror } from "../../composables/useCodeMirror";
import { formatJsonText, hasSingleQuotedString } from "./jsonFieldFormat";
import { buildJsonHighlighting } from "./jsonFieldHighlight";

const props = defineProps<{
    /** 字段当前草稿值（由父组件 `editing[key]` 提供）。 */
    modelValue: string;
    /** 控件 id（与 `controlId(field)` 一致，保持 label 关联）。 */
    controlId: string;
    /** 可选标签 id。 */
    labelId?: string;
    /** 测试 id 前缀，形如 `config-json-<domain>-<key>`。 */
    testId: string;
    /** 禁用态（只读 / 无权限 / 层只读）。 */
    disabled?: boolean;
    /**
     * task-34：宿主高度/外观的**调用方**覆盖（Tailwind class）。
     *
     * <p>默认宿主是 `max-h-64`；API 请求模板需要更高的编辑区（原 `<textarea min-h-80>`）。
     * 用「调用方传 class」而不是在组件里加 height 枚举：差异留在调用方，其它使用者（配置域）
     * 的观感一个像素都不动。</p>
     *
     * <p>task-1444：默认高度从 `max-h-64` 放宽到 `max-h-80`，且**调用方给了 hostClass 时
     * 不再叠加默认 max-height**。两个 max-height 工具类同时出现时谁生效取决于生成顺序，
     * API 模板的 `max-h-[60vh]` 曾被 `max-h-64` 压回 256px，看起来像被折叠。</p>
     */
    hostClass?: string;
    /**
     * task-1683：卡片本身已经提供容器边界时，去掉宿主边框，避免 JSON 编辑器出现
     * 内外两层边框。焦点环仍由 CodeMirror 的 `cmFocus` 提供，不随边框一起移除。
     */
    frameless?: boolean;
}>();

const emit = defineEmits<{
    "update:modelValue": [value: string];
}>();

const { t } = useI18n();

const host = ref<HTMLElement | null>(null);
/** 非法 JSON 的解析错误（判据 ②：提示，但**绝不改写原文**）。 */
const error = ref<string | null>(null);
const errorKind = ref<"syntax" | "single-quotes" | null>(null);
/**
 * 最近一次**已知来源**的文本：编辑器自身 emit、seed 格式化、formatNow 都写它。
 * `watch(modelValue)` 只有遇到「不认识的」外部值时才是模板切换/重置，需要重新格式化；
 * 用户敲键产生的外部回灌与上次一致，不会反复重排。
 */
let lastKnown = props.modelValue;
/** 「重置」回到最近一次外部载入值（格式化后的形态），不是回到空串。 */
let resetBaseline = props.modelValue;
const VARIABLE_TOKEN = `\${xh.user_input}`;

const errorMessage = computed(() =>
    errorKind.value === "single-quotes"
        ? t("settings.jsonFieldDoubleQuotes")
        : t("settings.jsonFieldInvalid"),
);
const frameClasses = computed(() =>
    props.frameless ? [] : ["border", "border-input", "rounded-lg", "hover:border-ring"],
);

/**
 * task-34：**产品级**插入入口 —— 模板面板的「可用变量」要往光标处插 `${xh.xxx}`。
 * 这不是测试后门（测试仍走 `jsonEditorAsserts`），是给调用方的正常 API。
 */
function insertText(text: string): void {
    const v = view.value;
    if (!v || props.disabled) return;
    const { from, to } = v.state.selection.main;
    v.dispatch({ changes: { from, to, insert: text }, selection: { anchor: from + text.length } });
    v.focus();
    lastKnown = v.state.doc.toString();
    emit("update:modelValue", lastKnown);
}
defineExpose({ insertText });

/** 把 CM6 的当前文档整体替换成 `text`（不动外部 modelValue 的话由调用方决定）。 */
function replaceDoc(text: string): void {
    const v = view.value;
    if (!v) return;
    if (v.state.doc.toString() === text) return;
    v.dispatch({ changes: { from: 0, to: v.state.doc.length, insert: text } });
}

/**
 * 判据 ①：**首次**拿到值 → 格式化成缩进态。
 * 判据 ②：解析失败 ⇒ `formatJsonText` 返回原文，这里把原文写进编辑器 + 显示错误，
 *          **一个字都不改**。
 */
function formatExternal(raw: string): void {
    if (raw === "") {
        error.value = null;
        errorKind.value = null;
        lastKnown = raw;
        resetBaseline = raw;
        return;
    }
    const result = formatJsonText(raw);
    error.value = result.error;
    errorKind.value = result.errorKind;
    lastKnown = result.text;
    resetBaseline = result.text;
    if (result.text !== raw) {
        replaceDoc(result.text);
        emit("update:modelValue", result.text);
    }
}

const { view, mount } = useCodeMirror({
    modelValue: computed(() => props.modelValue),
    readonly: computed(() => props.disabled ?? false),
    extensions: [
        lineNumbers(),
        history(),
        keymap.of([
            {
                key: "Mod-Shift-f",
                run: () => {
                    formatNow();
                    return true;
                },
            },
            {
                key: "Mod-Shift-c",
                run: () => {
                    void copyAll();
                    return true;
                },
            },
            {
                key: "Mod-Shift-r",
                run: () => {
                    resetNow();
                    return true;
                },
            },
            {
                key: "Mod-Shift-i",
                run: () => {
                    insertVariable();
                    return true;
                },
            },
            ...defaultKeymap,
            ...historyKeymap,
        ]),
        EditorView.contentAttributes.of(props.labelId ? { "aria-labelledby": props.labelId } : {}),
        json(),
        // task-286：lang-json 只负责解析，上色要主题给（cmTheme 是 Markdown 调的，
        // 与 @lezer/json 的 tag 只交集一个 `string`）。此处补 JSON 专用两级样式。
        ...buildJsonHighlighting(),
        EditorView.lineWrapping,
    ],
    onChange: (value: string) => {
        lastKnown = value;
        // 不重排，只对最常见的 JSON 误区给即时提示；完整解析仍由载入/格式化触发。
        if (hasSingleQuotedString(value)) {
            error.value = "single-quoted string";
            errorKind.value = "single-quotes";
        } else if (errorKind.value === "single-quotes") {
            error.value = null;
            errorKind.value = null;
        }
        emit("update:modelValue", value);
    },
});

onMounted(() => {
    mount(host.value);
    formatExternal(props.modelValue);
});

/**
 * 外部值变化：模板切换 / 层数据到达 / 重置时才格式化。
 *
 * <p>判据不是「只做一次」——同一个组件实例会在模板列表里换 `bodySource`，
 * 只做一次会让第二次选中的内置模板保留压缩态。区分办法是 `lastKnown`：
 * 编辑器自己发出并回灌的值与它相同，外部替换（不同值）才重新格式化。</p>
 */
watch(
    () => props.modelValue,
    (next) => {
        if (next === lastKnown) return;
        // 已被清空（handleReset）⇒ 错误一并清掉。
        formatExternal(next);
    },
);

/** 用户显式点「格式化」：失败仍保留原文 + 提示（判据 ②）。 */
function formatNow(): void {
    const v = view.value;
    const raw = v ? v.state.doc.toString() : props.modelValue;
    const result = formatJsonText(raw);
    error.value = result.error;
    errorKind.value = result.errorKind;
    if (result.error === null && v && result.text !== raw) {
        replaceDoc(result.text);
        lastKnown = result.text;
        emit("update:modelValue", result.text);
    }
}

function resetNow(): void {
    if (props.disabled) return;
    replaceDoc(resetBaseline);
    lastKnown = resetBaseline;
    error.value = null;
    errorKind.value = null;
    emit("update:modelValue", resetBaseline);
}

function insertVariable(): void {
    insertText(VARIABLE_TOKEN);
}

async function copyAll(): Promise<void> {
    const v = view.value;
    const text = v ? v.state.doc.toString() : props.modelValue;
    try {
        await navigator.clipboard.writeText(text);
        toast.success(t("chat.copied"));
    } catch {
        toast.error(t("common.error"));
    }
}
</script>

<template>
    <div class="min-w-0 flex-1 flex flex-col gap-1">
        <div class="flex flex-wrap items-center gap-x-2 gap-y-1">
            <button
                type="button"
                :data-testid="`${testId}-format`"
                class="rounded px-1.5 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground disabled:opacity-50"
                :disabled="disabled"
                @click="formatNow"
            >
                {{ t("settings.jsonFormat") }}
                <kbd class="ml-1 rounded border px-1 font-mono text-[10px]">Ctrl+Shift+F</kbd>
            </button>
            <button
                type="button"
                :data-testid="`${testId}-copy`"
                class="rounded px-1.5 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
                @click="copyAll"
            >
                {{ t("chat.copy") }}
                <kbd class="ml-1 rounded border px-1 font-mono text-[10px]">Ctrl+Shift+C</kbd>
            </button>
            <button
                type="button"
                :data-testid="`${testId}-reset`"
                class="rounded px-1.5 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground disabled:opacity-50"
                :disabled="disabled"
                @click="resetNow"
            >
                {{ t("common.reset") }}
                <kbd class="ml-1 rounded border px-1 font-mono text-[10px]">Ctrl+Shift+R</kbd>
            </button>
            <button
                type="button"
                :data-testid="`${testId}-insert-variable`"
                class="rounded px-1.5 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground disabled:opacity-50"
                :disabled="disabled"
                @click="insertVariable"
            >
                {{ t("settings.apiRequest.variables") }}
                <kbd class="ml-1 rounded border px-1 font-mono text-[10px]">Ctrl+Shift+I</kbd>
            </button>
        </div>
        <div
            :id="controlId"
            ref="host"
            :data-testid="testId"
            :class="[
                'min-w-0 cursor-text overflow-x-hidden overflow-y-auto bg-background font-mono text-sm outline-none transition-colors',
                frameClasses,
                hostClass ?? 'max-h-80',
            ]"
            :aria-invalid="error ? 'true' : undefined"
        ></div>
        <div class="flex items-center gap-2">
            <p
                v-if="error"
                :data-testid="`${testId}-error`"
                class="min-w-0 flex-1 truncate text-xs text-destructive"
                :title="`${t('settings.jsonFieldInvalidDetail')}: ${error}`"
            >
                {{ errorMessage }}
            </p>
            <p v-else class="min-w-0 flex-1 text-xs text-muted-foreground">
                {{ t("settings.jsonValid") }}
            </p>
        </div>
    </div>
</template>
