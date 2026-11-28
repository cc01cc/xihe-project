import { isUuid } from "./uuid";

/**
 * task-1533｜对外短标识的唯一实现（显示 / 复制 / URL 三段共用这一个函数）。
 *
 * <p><b>为什么要有这一层</b>：36 字符带中划线的主键既读不出差异，双击还只能选中一段。
 * 在此之前仓里同时漂着三套截断口径 —— 页签取十六进制前 8 位、run 头取去横线前 6 位、
 * 成员详情直接印 36 位全量。同一个 UUID 在三个地方长得不一样，用户拿一处去另一处比对
 * 必然失败。本模块把口径收成一个。</p>
 *
 * <p><b>编码</b>：标准 Crockford Base32（`0123456789ABCDEFGHJKMNPQRSTVWXYZ`）。
 * 128 位主键按 5 bit 大端定长打包 ⇒ 26 字符可无损还原；对外只取前 `SHORT_ID_LENGTH` 位。
 * 字母表天然不含 `I`/`L`/`O`/`U`，歧义靠这一点消掉，**不再**从字母表里去掉 `0`/`1`
 * （去掉只剩 30 个符号，5 bit 打包就不成立，26 字符也就还原不了 UUID）。</p>
 *
 * <p><b>为什么展示层不做反向还原</b>：10 位前缀不可逆（B 段据此在服务端落 `short_code`
 * 列 + 唯一索引）。展示层拿到的短码是**寻址键**，不是 UUID 的压缩表示，真源永远是 UUID。</p>
 *
 * <p><b>跨语言一致性红线</b>：CP 侧 `ShortCodes.java` 必须与本文件逐语义同源（同样 5 bit
 * 大端打包、同样取前 10 位、同样小写输出）。UI 算出的短码与库里存的不一致 = 深链集体失效。
 * 改一侧必须同批改另一侧。</p>
 */

/** 标准 Crockford Base32 字母表（32 个符号，无 I/L/O/U）。 */
export const CROCKFORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

/** 对外短码的默认长度。 */
export const SHORT_ID_LENGTH = 10;

/** 前缀冲突时的递增上限（git 短 SHA 规则：10 → 11 → 12）。 */
export const SHORT_ID_MAX_LENGTH = 12;

/** UUID 打包后的总长度：`ceil(128 / 5)` = 26，最高位字符只装 128 mod 5 = 3 bit。 */
const ENCODED_UUID_LENGTH = 26;

/** 非 UUID 指纹（sha256 摘要等）的展示长度；`shortId.ts` 是本仓唯一的对外截断实现。 */
const DIGEST_SHORT_LENGTH = 8;

/**
 * 手敲歧义的别名归一表（输入框与 B 段解析层共用）。
 *
 * <p>字母表里没有 `I`/`L`/`O`/`U`，所以用户敲进这四个字符时它**一定**是别名，
 * 映射回唯一可能的本尊即可，不存在「两个合法字符抢同一个槽」的二义性。</p>
 */
const ALIAS_TO_CANONICAL: Readonly<Record<string, string>> = Object.freeze({
    I: "1",
    L: "1",
    O: "0",
    U: "V",
});

/** 把 32 位十六进制主键按 5 bit 大端打包成 26 个 Crockford 字符。 */
function encodeHex32(hex32: string): string {
    const codeUnits: string[] = Array.from({ length: ENCODED_UUID_LENGTH });
    let bits = BigInt("0x" + hex32);
    // 从最低位起逐段取 5 bit（高位先落位），保证与 Java 侧 BigInteger 打包同序。
    for (let index = ENCODED_UUID_LENGTH - 1; index >= 0; index -= 1) {
        codeUnits[index] = CROCKFORD_ALPHABET[Number(bits & 31n)];
        bits >>= 5n;
    }
    return codeUnits.join("");
}

/**
 * UUID → 26 字符 Crockford 全量编码（可无损还原，供「复制完整值」与排障用）。
 *
 * <p>非 UUID 形状一律返回 `null`：本函数是**身份编码**，不是字符串美化。
 * 拿到 slug 就交回 `null` 让调用方走原样显示，绝不猜。</p>
 */
export function encodeUuid(value: string | null | undefined): string | null {
    if (!isUuid(value)) return null;
    return encodeHex32(value.trim().replace(/-/g, ""));
}

/**
 * 对外呈现的短标识。
 *
 * <p><b>形状感知是硬要求</b>：仓里并非所有 `*Id` 都是 UUID —— `apiTypeId` 是
 * `openai-chat-completions` 这种 slug，执行配置摘要还是 sha256。对非 UUID 原样返回
 * 才是对的：这些值本身不比 36 字符长，截断反而丢信息。</p>
 *
 * <p>输出统一小写，让 URL 段、复制值、展示值三者同形 —— 复制出来能直接贴进地址栏。</p>
 */
export function shortId(value: string | null | undefined, fallback = ""): string {
    const raw = (value ?? "").trim();
    if (!raw) return fallback;
    const encoded = encodeUuid(raw);
    if (encoded === null) return raw;
    return encoded.slice(0, SHORT_ID_LENGTH).toLowerCase();
}

/**
 * 对外呈现的**指纹/摘要**短值：UUID 走短标识，其余（sha256 摘要、连接串）截前缀加省略号。
 *
 * <p>与 `shortId()` 分开是因为语义不同：`shortId()` 对非 UUID 原样透传（摘要 64 字符整条印进
 * 表格会撑破版面），而指纹面板要的恰恰是「只看头几位、后面用省略号」。两种形状都只在这里
 * 实现一次，调用点不许再各写一套 `slice`。</p>
 */
export function shortDigest(
    value: string | null | undefined,
    fallback = "",
    length = DIGEST_SHORT_LENGTH,
): string {
    const raw = (value ?? "").trim();
    if (!raw) return fallback;
    const encoded = encodeUuid(raw);
    if (encoded !== null) return encoded.slice(0, SHORT_ID_LENGTH).toLowerCase();
    return raw.length <= length ? raw : `${raw.slice(0, length)}…`;
}

/**
 * 展示用短码：**优先**用服务端下发的权威 `shortCode`，没有才现算。
 *
 * <p>库里因冲突延长到 11/12 位的行，`shortId(uuid)` 只会算出 10 位前缀 —— 拿它当链接
 * 会命不中。凡是响应体带了 `shortCode` 的地方都必须走这里，不能自己截。</p>
 */
export function displayShortCode(
    shortCode: string | null | undefined,
    uuid: string | null | undefined,
    fallback = "",
): string {
    const authoritative = (shortCode ?? "").trim();
    if (authoritative) return authoritative.toLowerCase();
    return shortId(uuid, fallback);
}

/** 短码生成失败：10/11/12 三级前缀全部撞上既存行（真撞到说明数据已不正常）。 */
export class ShortIdCollisionError extends Error {
    constructor(uuid: string) {
        super(`short code collides at every length up to ${SHORT_ID_MAX_LENGTH}: ${uuid}`);
        this.name = "ShortIdCollisionError";
    }
}

/**
 * 按 git 短 SHA 规则递增取唯一前缀：10 → 11 → 12，最多三级。
 *
 * <p>`isTaken` 由调用方给出（CP 侧就是「该长度下 `short_code` 是否已被占」）。
 * 三级都撞 ⇒ 抛错，绝不静默降级成随机串或退回 UUID —— 那会让同一行有两个寻址键。
 * 本函数是算法的**规范实现**（CP 的 Java 版与它逐语义同源），同时供证据档复算。</p>
 */
export function deriveShortId(uuid: string, isTaken: (candidate: string) => boolean): string {
    const encoded = encodeUuid(uuid);
    if (encoded === null) throw new TypeError("deriveShortId requires a UUID");
    const lower = encoded.toLowerCase();
    for (let length = SHORT_ID_LENGTH; length <= SHORT_ID_MAX_LENGTH; length += 1) {
        const candidate = lower.slice(0, length);
        if (!isTaken(candidate)) return candidate;
    }
    throw new ShortIdCollisionError(uuid);
}

/**
 * 归一用户手敲的短码：大小写不敏感 + 别名映射；非法即 `null`。
 *
 * <p>只在「整串都是合法短码字符」时返回结果：混进中划线、空格或越界符号一律判 `null`，
 * 让调用方明确报「这不是合法短码」，而不是悄悄删几位去凑。</p>
 */
export function normalizeShortCode(value: string | null | undefined): string | null {
    const raw = (value ?? "").trim().toUpperCase();
    if (raw.length < SHORT_ID_LENGTH || raw.length > SHORT_ID_MAX_LENGTH) return null;
    let canonical = "";
    for (const char of raw) {
        const alias: string | undefined = ALIAS_TO_CANONICAL[char];
        const resolved = alias ?? char;
        if (!CROCKFORD_ALPHABET.includes(resolved)) return null;
        canonical += resolved;
    }
    return canonical.toLowerCase();
}
