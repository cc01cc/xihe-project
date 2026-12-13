/**
 * ui-mock-shot 的 --extra-shot 与 CLI 参数解析。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import path from "node:path";
import process from "node:process";
import { parseArgs as parseNodeArgs } from "node:util";
import { uiRoot } from "./base.mjs";
import { EXTRA_SHOT_FIELDS, parseViewportSize } from "./focus.mjs";

export function parseExtraShot(spec) {
    // 先按 `;` 切字段段：第一段是 id:name:path[:key=value]，其余段都是 key=value。
    const [head, ...tail] = String(spec).split(";");
    const parts = head.split(":");
    if (parts.length < 3) {
        throw new Error("--extra-shot 需要 <id>:<name>:<path>[;key=value…]，收到: " + spec);
    }
    const id = parts.shift().trim();
    const name = parts.shift().trim();
    const rest = parts.join(":");
    // 字段段起点 = 第一个 `:<key>=` 标记；之前的都是路径（路径里允许出现 `:`）。
    const marker = rest.search(/:(focus|tab|expectFocus)=/);
    const route = (marker >= 0 ? rest.slice(0, marker) : rest).trim();
    const fields = marker >= 0 ? [rest.slice(marker + 1), ...tail] : tail;
    if (!id || !name || !route.startsWith("/")) {
        throw new Error("--extra-shot 的 id/name 不能空，path 必须以 / 开头，收到: " + spec);
    }
    const shot = { id, name, path: route, app: true, adHoc: true };
    for (const field of fields) {
        const eq = field.indexOf("=");
        const key = eq >= 0 ? field.slice(0, eq).trim() : field.trim();
        const value = eq >= 0 ? field.slice(eq + 1).trim() : "";
        if (!EXTRA_SHOT_FIELDS.includes(key)) {
            throw new Error(
                "--extra-shot 只接受 " +
                    EXTRA_SHOT_FIELDS.join(" / ") +
                    " 三种字段，收到: " +
                    JSON.stringify(field) +
                    "（完整写法见 --help）",
            );
        }
        if (value === "") {
            throw new Error("--extra-shot 的 " + key + "= 不能为空，收到: " + spec);
        }
        if (key === "tab") {
            const times = Number(value);
            if (!Number.isInteger(times)) {
                throw new Error("--extra-shot 的 tab= 必须是整数，收到: " + value);
            }
            shot.tab = times;
            continue;
        }
        if (key === "viewport") {
            // 形态在解析阶段就校验（与 tab= 同节奏）：配置错不许留到开拍时才暴露。
            const size = parseViewportSize(value);
            shot.viewport = size.width + "x" + size.height;
            continue;
        }
        if (key === "expand") {
            // 可重复：按声明顺序连点（与 SHOTS 的数组形态同义）。
            shot.expand = (shot.expand ?? []).concat(value);
            continue;
        }
        shot[key] = (shot[key] ?? []).concat(value);
    }
    return shot;
}

export function parseArgs(argv) {
    const opts = {
        url: null,
        out: path.resolve(uiRoot, "../../.tmp/xh/ui-mock-shot"),
        channel: "chrome-beta",
        // 可重复传；用途是把「同一 commit 两批图不一样」的变量逐个关掉（合成路径 / GPU 开关）。
        chromiumArgs: [],
        only: null,
        allowDirty: false,
        dirtyProof: null,
        // 临时加拍镜头的原始规格（<id>:<name>:<path>），可重复；见 parseExtraShot
        extraShots: [],
        selftest: false,
        // 同调用跑两遍逐镜比 sha（默认关 ⇒ 日常出图零开销；发布/交付批次必跑）。
        verifyStable: false,
    };
    const normalized = [];
    for (let i = 0; i < argv.length; i += 1) {
        const token = argv[i];
        const next = argv[i + 1];
        if (
            (token === "--chromium-arg" || token === "--extra-shot") &&
            next !== undefined &&
            next.startsWith("-") &&
            next !== "-"
        ) {
            normalized.push(`${token}=${next}`);
            i += 1;
        } else {
            normalized.push(token);
        }
    }
    const { values } = parseNodeArgs({
        args: normalized,
        options: {
            url: { type: "string" },
            out: { type: "string" },
            channel: { type: "string" },
            only: { type: "string" },
            "dirty-proof": { type: "string" },
            selftest: { type: "boolean" },
            "verify-stable": { type: "boolean" },
            "allow-dirty": { type: "boolean" },
            help: { type: "boolean", short: "h" },
            "chromium-arg": { type: "string", multiple: true },
            "extra-shot": { type: "string", multiple: true },
        },
        strict: true,
        allowPositionals: true,
    });
    const listOf = (value) =>
        value === undefined ? [] : (Array.isArray(value) ? value : [value]).map(String);
    const oneOf = (value) => (value === undefined ? undefined : String(value));
    if (oneOf(values.url) !== undefined) opts.url = oneOf(values.url);
    if (oneOf(values.out) !== undefined) opts.out = path.resolve(process.cwd(), oneOf(values.out));
    if (oneOf(values.channel) !== undefined) opts.channel = oneOf(values.channel);
    opts.chromiumArgs = listOf(values["chromium-arg"]).map((item) => {
        if (item.length === 0)
            throw new Error("--chromium-arg 需要一个值，例如 --chromium-arg=--disable-gpu");
        return item;
    });
    if (oneOf(values.only) !== undefined) {
        opts.only = new Set(
            oneOf(values.only)
                .split(",")
                .map((item) => item.trim())
                .filter(Boolean),
        );
    }
    opts.extraShots = listOf(values["extra-shot"]).map((item) => {
        if (item.length === 0) throw new Error("--extra-shot 用空格传值，不用 =");
        return item;
    });
    // 只跑探活自检：不起浏览器、不需要 dev server，秒级返回（负例必须快速失败）。
    if (values.selftest === true) opts.selftest = true;
    // 把「跨批一致」从人工发现变门 —— 同调用两遍逐镜比 sha，不等 exit 1 点名。
    if (values["verify-stable"] === true) opts.verifyStable = true;
    if (oneOf(values["dirty-proof"]) !== undefined) {
        opts.dirtyProof = path.resolve(process.cwd(), oneOf(values["dirty-proof"]));
    }
    // 只用于自查迭代：脏树出的图不得当交付批次，manifest 里会留 allowDirty: true。
    if (values["allow-dirty"] === true) opts.allowDirty = true;
    if (values.help === true) {
        process.stdout.write(
            [
                "用法: node packages/ui/scripts/ui-mock-shot.mjs [--url <base>] [--out <dir>] [--only 01,04] [--channel <chrome-beta|chrome>] [--chromium-arg=<arg> …] [--extra-shot <id>:<name>:<path>[;focus=<sel>][;tab=<n>][;expectFocus=<sel>] …] [--allow-dirty] [--dirty-proof <json>] [--selftest]",
                "--extra-shot 可重复传：临时加拍一镜（真路由真组件、同样双拍比 sha），不进 SHOTS 批次定义；manifest 里该镜带 adHoc: true。",
                "  焦点步骤可写在同一个参数里，字段用 ; 分隔：--extra-shot 't40:focus:/workspace/<uuid>/session/<sid>:focus=[data-testid=chat-input];tab=2'（值里的 : 不会被拆坏）。",
                "  三种焦点字段：focus=<CSS 选择器>（脚本聚焦，可重复）／tab=<整数>（键盘路径，与 focus 互斥）／expectFocus=<CSS 选择器>（拍前断言 activeElement 命中）。",
                "  视口字段：viewport=<宽>x<高>（如 900x1400）—— 导航前生效，且**同时决定输出画布**（图就是 900x1400）；用于拍 lg:hidden 的抽屉/Sheet 触发器。",
                "  点击字段：expand=<CSS 选择器>（可重复，按序连点）—— 抽屉/Sheet 这类「要先点开才有」的画面必须用它。",
                "  注意：同一次调用里既 --only 又 --extra-shot 时，--only 必须点名额外镜头的 id，否则它会被过滤掉。",
                "--chromium-arg 可重复传，原样进 chromium.launch 的 args（例：--chromium-arg=--disable-gpu 强制软件合成）；它和 channel/版本一起写进 manifest.browser。",
                "工作树脏时默认 exit 1；--allow-dirty **必须**配 --dirty-proof <json>（每个脏路径一条可复算命令 + 实际输出，脚本亲自跑并记录），单独传 --allow-dirty 无效。",
                "--selftest 只跑探活自检（不开浏览器、不起 dev server），用于验证「探不到要快速失败且报全 URL」。",
            ].join("\n") + "\n",
        );
        process.exit(0);
    }
    return opts;
}

/** 让系统给一个空闲端口，避免与别人已起的 dev server 抢口。 */
