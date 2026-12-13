/**
 * lint-warnings 自检 ⑨–⑭（--write-baseline 收账边界）。
 *
 * <p>由 `check-lint-warnings.mjs` 拆分而来。
 */
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { writeBaseline } from "./core.mjs";
import { foreignGrowth } from "./areas.mjs";

export function runScopeChecks(dir, report) {
    let failed = 0;
    let checked = 0;
    // ⑨ errors > 0 时 writeBaseline **拒绝写盘** ⇒ 退出码 2 且文件 sha256 不变（收紧自「照写再 exit 1」）。
    {
        const target = join(dir, "baseline-guarded.json");
        const original = '{\n    "total": 709,\n    "errors": 0\n}\n';
        writeFileSync(target, original, "utf8");
        const shaOf = (path) => createHash("sha256").update(readFileSync(path)).digest("hex");
        const before = shaOf(target);
        const refused = writeBaseline({
            baselinePath: target,
            payload: { total: 1 },
            errors: 2,
            format: () => {},
        });
        const unchanged = shaOf(target) === before;
        checked += 1;
        if (refused !== 2 || !unchanged) {
            failed += 1;
            report.error(
                "FAIL ⑨ errors>0 必须拒绝写盘 ⇒ 退出码 " +
                    refused +
                    "（期望 2），文件不变=" +
                    unchanged,
            );
        } else {
            report.log("PASS ⑨ errors>0 ⇒ 拒绝写盘（exit 2）且 sha256 不变");
        }
    }
    // ⑩–⑭ `--write-baseline` 的收账边界（scope 外的他人新增不得被吸收）。
    {
        const shaOf = (path) => createHash("sha256").update(readFileSync(path)).digest("hex");
        /** 按 `locations` 造一份 now/base 形状（byRule/total 由它派生，避免两处手写不一致）。 */
        const shape = (locationsByRule) => {
            const locations = {};
            const byRule = {};
            for (const [rule, ats] of Object.entries(locationsByRule)) {
                locations[rule] = [...ats].sort();
                byRule[rule] = ats.length;
            }
            return {
                total: Object.values(byRule).reduce((sum, n) => sum + n, 0),
                errors: 0,
                byRule,
                locations,
            };
        };
        const baseCase = shape({ "import(first)": ["a.ts:1", "b.ts:1"] });
        const mine = shape({ "import(first)": ["a.ts:1", "b.ts:1", "src/mine/x.ts:3"] });
        const theirs = shape({ "import(first)": ["a.ts:1", "b.ts:1", "src/other/y.ts:5"] });
        const flat = shape({ "import(first)": ["a.ts:1", "b.ts:1"] });
        const scopeCases = [
            ["⑩ scope 覆盖新增 ⇒ 0 处越界（可写）", mine, ["src/mine/"], 0],
            ["⑪ scope 外新增 ⇒ 1 处越界且点名 rule+file", theirs, ["src/mine/"], 1],
            ["⑫ 未给 --scope ⇒ 任何新增都越界", mine, [], 1],
            ["⑬ 无新增 ⇒ 0 处越界（幂等前提）", flat, [], 0],
        ];
        for (const [name, nowFixture, scopes, want] of scopeCases) {
            checked += 1;
            const got = foreignGrowth(nowFixture, baseCase, scopes);
            const namedOk =
                got.length === 0 ||
                (got[0].rule === "import(first)" && got[0].file.startsWith("src/"));
            if (got.length !== want || !namedOk) {
                failed += 1;
                report.error(
                    "FAIL " +
                        name +
                        " ⇒ 越界 " +
                        got.length +
                        "（期望 " +
                        want +
                        "）" +
                        JSON.stringify(got),
                );
            } else {
                report.log("PASS " + name);
            }
        }
        // ⑭ 同 payload 连写两次 ⇒ 逐字节不变（--write-baseline 幂等的前提）
        {
            const target = join(dir, "idempotent-baseline.json");
            writeFileSync(target, '{\n    "total": 0\n}\n', "utf8");
            const payload = {
                total: 2,
                errors: 0,
                files: 1,
                byRule: { "import(first)": 2 },
                locations: { "import(first)": ["a.ts:1", "b.ts:1"] },
            };
            const firstExit = writeBaseline({
                baselinePath: target,
                payload,
                errors: 0,
                format: () => {},
            });
            const first = shaOf(target);
            const secondExit = writeBaseline({
                baselinePath: target,
                payload,
                errors: 0,
                format: () => {},
            });
            const second = shaOf(target);
            checked += 1;
            if (firstExit !== 0 || secondExit !== 0 || first !== second) {
                failed += 1;
                report.error(
                    "FAIL ⑭ 同 payload 连写两次必须字节不变 ⇒ exit " +
                        firstExit +
                        "/" +
                        secondExit +
                        "，sha 相同=" +
                        (first === second),
                );
            } else {
                report.log("PASS ⑭ 同 payload 连写两次 ⇒ 字节不变");
            }
        }
    }
    return { checked, failed };
}
