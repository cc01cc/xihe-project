/**
 * `src/tests` 的两条自检：夹具契约与 logger 脱敏（原 `workspaceFixture.spec.ts` 与
 * `src/tests/lib/logger.spec.ts` 合册，零覆盖损失）。
 *
 * 为什么同册：两者都只守「测试基础设施自身不产生静默绿」—— 夹具漏填必填项、logger 把
 * token 原样落库，都属于断言照绿而缺陷被掩盖的那类问题。
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { LogLevel } from "../lib/logger";
import { WORKSPACE_REQUIRED_FIELDS, makeWorkspace } from "./setup";

/**
 * `makeWorkspace()` 自身的契约守卫（task-172）。
 *
 * 为什么值得一条用例：工厂的价值全在「8 项必填一个都不少」—— 少一项，用它迁移的 spec 就退回
 * 「页面读 `generation` 拿到 `undefined` 也算过」的静默绿。而 `check-fixture-schema.mjs` 只认
 * **字面量**夹具，`makeWorkspace(...)` 是函数调用它看不见（task-172 实测：迁移后该文件从它的清单里
 * 直接消失，不是变绿）⇒ 这里补一条能看见的判据。
 */

describe("makeWorkspace：契约 required 8 项", () => {
    it("默认返回值含全部必填字段（openapi.yaml:6594 的 required）", () => {
        const workspace = makeWorkspace();
        expect(WORKSPACE_REQUIRED_FIELDS).toHaveLength(8);
        for (const field of WORKSPACE_REQUIRED_FIELDS) {
            expect(workspace).toHaveProperty(field);
            expect(workspace[field]).not.toBeUndefined();
        }
    });

    it("不替用例编造 roots（「没有 roots 投影」与「空 roots」必须仍可区分）", () => {
        expect(makeWorkspace()).not.toHaveProperty("roots");
        expect(makeWorkspace({ roots: [] }).roots).toEqual([]);
    });

    it("overrides 覆盖必填项，且契约可选字段原样透传", () => {
        const workspace = makeWorkspace({
            id: "ws-1",
            name: "多根工作区",
            generation: 7,
            hostPath: "H:/mock/alpha",
            workspaceRole: "OWNER",
        });
        expect(workspace.id).toBe("ws-1");
        expect(workspace.name).toBe("多根工作区");
        expect(workspace.generation).toBe(7);
        expect(workspace.hostPath).toBe("H:/mock/alpha");
        expect(workspace.workspaceRole).toBe("OWNER");
        // 未被覆盖的必填项仍由默认值兜住。
        expect(workspace.ownerId).toBe(makeWorkspace().ownerId);
    });
});

type MockLogEntry = {
    id?: number;
    timestamp: number;
    level: LogLevel;
    message: string;
    data?: unknown;
};

type MockLogCollection = {
    limit: (count: number) => MockLogCollection;
    toArray: () => Promise<MockLogEntry[]>;
};

// Mock Dexie
const mockTable = vi.hoisted(() => ({
    add: vi.fn<(entry: MockLogEntry) => Promise<number>>().mockResolvedValue(1),
    count: vi.fn<() => Promise<number>>().mockResolvedValue(0),
    orderBy: vi.fn<(index: string) => MockLogCollection>().mockReturnThis(),
    toArray: vi.fn<() => Promise<MockLogEntry[]>>().mockResolvedValue([]),
    bulkDelete: vi.fn<(ids: number[]) => Promise<void>>().mockResolvedValue(undefined),
    clear: vi.fn<() => Promise<void>>().mockResolvedValue(undefined),
    limit: vi.fn<(count: number) => MockLogCollection>().mockReturnThis(),
}));
type MockDexie = {
    logs: typeof mockTable;
    version: (version: number) => MockDexie;
    stores: (schema: Record<string, string>) => MockDexie;
};
vi.mock("dexie", () => {
    class Dexie {
        logs!: typeof mockTable;
        version = vi.fn<(version: number) => MockDexie>().mockReturnThis();
        stores = vi
            .fn<(schema: Record<string, string>) => MockDexie>()
            .mockImplementation(function dexieStores(this: MockDexie) {
                this.logs = mockTable;
                return this;
            });
    }
    // `logger.ts` 用命名导入 `{ Dexie }`（ESM 下 dexie 两个导出都提供）；这里把两个都给出，
    // 否则测试里 `class LogDatabase extends Dexie` 直接取不到基类。
    return { default: Dexie, Dexie };
});

describe("logger", () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it("should export logger singleton", async () => {
        const { logger } = await import("../lib/logger");
        expect(logger).toBeDefined();
        expect(typeof logger.info).toBe("function");
        expect(typeof logger.warn).toBe("function");
        expect(typeof logger.error).toBe("function");
        expect(typeof logger.debug).toBe("function");
    });

    it("should provide useLogger composable", async () => {
        const { useLogger } = await import("../lib/logger"),
            l = useLogger();
        expect(l).toBeDefined();
    });

    it("should have getLogs and exportLogs methods", async () => {
        const { logger } = await import("../lib/logger");
        expect(typeof logger.getLogs).toBe("function");
        expect(typeof logger.exportLogs).toBe("function");
        expect(typeof logger.download).toBe("function");
        expect(typeof logger.clearLogs).toBe("function");
    });

    it("should redact sensitive keys and secret patterns in persisted data", async () => {
        const { logger } = await import("../lib/logger");
        mockTable.add.mockClear();

        logger.info("auth ok", {
            token: "secret-token-value",
            nested: { authorization: "Bearer abc.def.ghi", keep: "visible" },
            list: [{ refreshToken: "refresh-secret" }],
        });
        logger.info(
            "Bearer sk-live-1234567890abcdef and eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.dGVzdHNpZw",
        );
        await new Promise((resolve) => setTimeout(resolve, 0));

        expect(mockTable.add).toHaveBeenCalled();
        const persisted = JSON.stringify(mockTable.add.mock.calls.map((call) => call[0]));
        expect(persisted).not.toContain("secret-token-value");
        expect(persisted).not.toContain("abc.def.ghi");
        expect(persisted).not.toContain("refresh-secret");
        expect(persisted).not.toContain("sk-live-1234567890abcdef");
        expect(persisted).not.toContain("eyJhbGciOiJIUzI1NiJ9");
        expect(persisted).toContain("visible");
        expect(persisted).toContain("***redacted***");
    });
});
