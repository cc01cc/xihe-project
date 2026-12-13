/**
 * `packages/xihe-cli/*.mjs` 是纯 JS 脚本（无 `.d.ts`），e2e 直接 import 时 TS 报 TS7016。
 *
 * <p>两条声明：</p>
 * <ul>
 *   <li>准备连接那个脚本给出**精确形状**（e2e 真的读它的字段）；</li>
 *   <li>其余脚本走宽松通配（它们只被夹具当黑盒调用，返回值在用例侧另断言）。</li>
 * </ul>
 *
 * <p>ambient 声明不能写相对模块名（TS2436），所以用通配模式；TS 取最长前缀匹配，
 * 具体脚本优先命中上一条。</p>
 */
declare module "*/prepare-agent-e2e-connection.mjs" {
    /** 幂等地准备一条 READY 的 agent 连接（已存在则复用，`created: false`）。 */
    export function prepareConnection(input: {
        env: Record<string, string | undefined>;
        fetchImpl?: typeof fetch;
        options: Record<string, string>;
    }): Promise<{
        connectionId: string;
        status: string;
        providerId: string;
        model: string;
        baseUrl: string;
        created: boolean;
        workspaceId: string;
    }>;
}

declare module "*.mjs";
