/**
 * GET /api/v1/presets/catalog?locale= 的 mock 夹具 —— **从 CP 源码派生，不抄第二份清单**。
 *
 * <p><b>选档理由（全量派生）</b>：手抄一个原子子集（如 e2e 夹具
 * `e2e/mock/helpers/stub-families.ts` 的 `ROLE_CATALOG_FIXTURE`）只够验身份投影里真会判的原子，
 * 子集本身就是「不是全集」。而预览车道的价值是「让人看见真实形态」：只给子集 ⇒ 角色编辑器的
 * 原子选择器缺项，等于把「可选原子」这件事在预览里说成只有手抄的那几项。**再手抄一份全量**
 * 就是「第二份清单」—— 手抄件随 CP 增原子必然滞后，且滞后时页面**看起来正常**（少几个选项没人报错）。
 * ⇒ 一律从 CP 源码派生全量，代价与边界见下方。</p>
 *
 * <p><b>派生来源（逐项，锚点见 ROLE_CATALOG_SOURCES）</b>：本模块在运行时读
 * `CP_POLICY_FILE` 登记的全部 Java 源文件（清单就是那个常量，不在这里抄个数）。
 * <b>本文件与 ROLE_CATALOG_SOURCES 一律按「符号名 / 标记串」指位，不写 CP 的行号</b> —— 派生器自己就是
 * `source.indexOf(marker)` 定位（见 declaredConstants / parenBodyAfter / methodBody），CP 挪动声明位置
 * 不会改变语义；而写死行号会随 CP 演进过期 —— 所以来源清单只认符号名，
 * `__tests__/roleCatalog.anchors.spec.ts` 钉住两件事：来源清单里不许出现 CP 行号，
 * 且清单点名的每个符号必须在对应 CP 文件里真找得到。</p>
 * <ul>
 *   <li>policy/ToolFaceRegistry.java —— `public static final String ACTION_*` 常量**声明值**与
 *       `builtinActionClasses()` 方法体（词汇表）。后者是 GrantIntersectionEvaluator 校验 grant 的集合
 *       （该方法体内注释原文：「a constant without this line is invisible」）。</li>
 *   <li>policy/PermissionAtomCatalog.java —— 原子**顺序**（`ACTION_ATOM_NAMES` /
 *       `CAPABILITY_ATOM_NAMES`）、resource 规则
 *       （`actionResource()` 委派给 `ResourceNamespaces.canonicalResourceFor()`：
 *       credential 族用 `credential:*`，其余 `*`）。</li>
 *   <li>policy/PermissionCatalogData.java —— scope_class（`INSTANCE_ONLY_ATOMS`）、
 *       agentPrincipalForbidden（`AGENT_FORBIDDEN_ATOMS`）、defaultGrants（`presetSeeds()`，含
 *       BASE_ATOMS / AGENT_BASE_ATOMS / USER_DEFAULT_ATOMS / CREDENTIAL_ATOMS / superAdminAtoms()）。
 *       这些集合已从 catalog façade 迁到数据类，派生必须读真源。</li>
 *   <li>policy/PermissionAtomLabels.java —— displayName（`build()` 里的 `put(labels, REF, 中文, 英文)` 逐条）。
 *       **两语都可派生** ⇒ 这里没有 e2e 夹具那条「en-US 也回 zh-CN」的妥协（e2e 夹具承认自己在猜）。</li>
 *   <li>policy/SystemGrantPresetCatalog.java —— presetSeeds() / mcpCeilingAtoms() façade。</li>
 * </ul>
 *
 * <p><b>边界（必须知道）</b>：① 这是**源码文本解析**，不是编译期契约 —— CP 改了声明形态
 * （换 record、改成 Map.of、把 list 拆成方法调用）会让 deriveRoleCatalog() **抛错**而不是静默少几项；
 * 抛错时 /presets/catalog 明确失败（**不是**回一个短清单冒充全量），单测同批红。
 * ② 派生只在 Node 侧发生（预览 mock 是 vite 中间件、单测是 forks 池）⇒ **本模块不得被浏览器入口 import**
 * （node:fs 在浏览器里不存在；目前唯一消费方是 api-server.ts，它只被 vite.config.ts 与单测 import）。
 * ③ defaultGrants 的 description 是源码字符串字面量的拼接结果，**不本地化** —— CP 的 PresetSeed
 * 描述本来就只有英文一份，UI 也不渲染它（RolesView 只消费 atoms / roles）。
 * ④ 本模块**不提供写面**：角色/绑定的 POST/PATCH/DELETE 仍走 404 兜底（CP 侧有配额、授权、
 * 409 状态机，只复刻一半就是「mock 里点得通、真栈 409」的假通过）。</p>
 */

import {
    atomDisplayName,
    atomVocabulary,
    canonicalResource,
    cpPolicyDir,
    defaultGrants,
    loadCpSources,
} from "./roleCatalogSources";
import type { MockRoleAtomView, MockRoleCatalogView } from "./roleCatalogSources";

export type {
    CpSourceFile,
    MockRoleAtomView,
    MockRoleCatalogView,
    MockRoleDefaultGrantView,
} from "./roleCatalogSources";

/**
 * 派生整份 RoleCatalogView（openapi `operationId: getRoleCatalog` 与
 * `RoleAtomView` / `RoleCatalogView` / `RoleDefaultGrantView` 三个 schema）。
 *
 * <p>locale 与服务端口径一致：en* ⇒ en-US 文案，其余 ⇒ zh-CN（PermissionAtomLabels 的 `normalize()`）。
 * 未知 locale 不是错误，回退 zh-CN 是 CP 的既有语义。</p>
 */
export function deriveRoleCatalog(locale = "zh-CN", dir = cpPolicyDir()): MockRoleCatalogView {
    const sources = loadCpSources(dir);
    const vocabulary = atomVocabulary(sources);
    const capabilitySet = new Set(vocabulary.capabilityAtoms);
    const atoms: MockRoleAtomView[] = [
        ...vocabulary.actionAtoms,
        ...vocabulary.capabilityAtoms,
    ].map((atomName) => ({
        name: atomName,
        scopeClass: vocabulary.instanceOnly.has(atomName) ? "instance" : "both",
        capability: capabilitySet.has(atomName),
        resource: canonicalResource(sources, atomName),
        displayName: atomDisplayName(sources, atomName, locale),
        agentPrincipalForbidden: vocabulary.agentForbidden.has(atomName),
    }));
    return { atoms, scopes: sources.scopes, defaultGrants: defaultGrants(sources, vocabulary) };
}

/** 派生来源清单（CP 改结构时这些锚点会先红在单测里）。 */
// 格式契约（roleCatalog.coverage.spec.ts 会按它解析，改格式前先改判据）：
// ① 条数固定 6；② 每条必须以 `<文件名>.java:` 开头（判据取 split(":")[0] 去 existsSync）；
// ③ 冒号后一律写**符号名**（常量/方法名），不写 CP 行号 —— 行号会随 CP 演进过期，符号名不会。
export const ROLE_CATALOG_SOURCES = [
    "ToolFaceRegistry.java: public static final String ACTION_* 常量声明 / builtinActionClasses() 词汇表",
    "PermissionAtomCatalog.java: actionResource() 资源命名空间规则",
    "PermissionAtomLabels.java: build() 内 put(labels, 常量引用, zh, en) 双语 displayName",
    "PermissionCatalogData.java: ACTION_ATOM_NAMES / CAPABILITY_ATOM_NAMES / INSTANCE_ONLY_ATOMS / AGENT_FORBIDDEN_ATOMS / presetSeeds()，展开 CREDENTIAL_ATOMS / BASE_ATOMS / AGENT_BASE_ATOMS / USER_DEFAULT_ATOMS",
    "SystemGrantPresetCatalog.java:presetSeeds() façade",
    "AccessScope.java: INSTANCE / WORKSPACE 常量 ⇒ scopes = instance / workspace",
] as const;

/**
 * 预览 mock 的入口：按 locale 取夹具，**懒派生 + 缓存**（每份 locale 只读一次 CP 源码）。
 *
 * <p>为什么不在模块顶层就派生：CP 源码缺失时（例如只检出 ui 包）顶层派生会让 **import 即抛**，
 * 也就是 api-server.ts / vite.config.ts 整个挂掉 —— 一条面的缺口会连坐整条 mock 车道。
 * 懒派生把失败面收窄到 `GET /presets/catalog` 本身（dispatch 里转 500 并带原因），
 * 其余端点照常。**仍然不静默**：失败不会回退成手抄表或空清单。</p>
 *
 * <p>locale 归一与服务端一致：`en*` ⇒ en-US，其余 ⇒ zh-CN（未知 locale 回退是 CP 既有语义）。</p>
 */
const catalogCache = new Map<string, MockRoleCatalogView>();

export function mockRoleCatalog(locale = "zh-CN"): MockRoleCatalogView {
    const key = locale.trim().toLowerCase().startsWith("en") ? "en-US" : "zh-CN";
    let view = catalogCache.get(key);
    if (view === undefined) {
        view = deriveRoleCatalog(key);
        catalogCache.set(key, view);
    }
    return view;
}
