import { spawnSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import test, { describe } from "node:test";
import assert from "node:assert/strict";
import { A03_ROOT } from "../paths.mts";

const REPO_ROOT = A03_ROOT;
const SOURCE = join(REPO_ROOT, "packages", "control-plane", "scripts", "ResetAdmin.java");
const PASSWORD_ENV = "XIHE_RESET_ADMIN_PASSWORD";
const SECRET = "pw-from-test-1234567890";

function findCryptoJar() {
    const base = join(homedir(), ".m2", "repository", "org", "springframework", "security", "spring-security-crypto");
    if (!existsSync(base)) return null;
    const versions = readdirSync(base)
        .filter((name) => existsSync(join(base, name, `spring-security-crypto-${name}.jar`)))
        .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
    if (versions.length === 0) return null;
    return join(base, versions.at(-1), `spring-security-crypto-${versions.at(-1)}.jar`);
}

const JAR = findCryptoJar();
const CAN_RUN_JAVA = JAR !== null && spawnSync("java", ["-version"], { encoding: "utf8" }).status === 0;
const SKIP_REASON = CAN_RUN_JAVA
    ? false
    : "需要 JDK + spring-security-crypto jar（~/.m2）；本机缺失时跳过 Java 侧用例";

function dryRun({ env = {}, input, args = [] } = {}) {
    const childEnv = { ...process.env, ...env };
    if (!(PASSWORD_ENV in env)) delete childEnv[PASSWORD_ENV];
    const result = spawnSync(
        "java",
        [
            "--class-path", JAR,
            SOURCE,
            "--dry-run",
            "--url", "jdbc:postgresql://localhost:1/bl523-none",
            ...args,
        ],
        { env: childEnv, input, encoding: "utf8", timeout: 60_000 },
    );
    return { status: result.status, stdout: result.stdout ?? "", stderr: result.stderr ?? "", error: result.error };
}

describe("ResetAdmin 输入优先级（stdin > env > --password）", { skip: SKIP_REASON }, () => {
    test("只有 env ⇒ source=env，且输出不含密码值", () => {
        const r = dryRun({ env: { [PASSWORD_ENV]: SECRET } });
        assert.equal(r.status, 0, r.stderr);
        assert.match(r.stdout, /password-source = env/);
        assert.ok(!r.stdout.includes(SECRET), "the value must never be printed");
    });

    test("stdin 与 env 同时存在 ⇒ 取 stdin（显式 --password-stdin）", () => {
        const r = dryRun({ env: { [PASSWORD_ENV]: "pw-from-env-1234567890" }, input: SECRET, args: ["--password-stdin"] });
        assert.equal(r.status, 0, r.stderr);
        assert.match(r.stdout, /password-source = stdin/);
        assert.match(r.stderr, /取 stdin/);
        assert.ok(!r.stdout.includes(SECRET));
    });

    test("只有 argv ⇒ source=argv 且打 deprecated WARN", () => {
        const r = dryRun({ args: ["--password", SECRET] });
        assert.equal(r.status, 0, r.stderr);
        assert.match(r.stdout, /password-source = argv/);
        assert.match(r.stderr, /已废弃/);
        assert.ok(!r.stdout.includes(SECRET), "the value must never be printed");
    });

    test("三路都缺 ⇒ 报 not-provided（不得谎报 generated；真实来源由 wrapper 决定）", () => {
        const r = dryRun({});
        assert.equal(r.status, 0, r.stderr);
        assert.match(r.stdout, /password-source = not-provided/);
        assert.ok(!/password-source = generated/.test(r.stdout), "dry-run 不得把'没传值'报成'将随机生成'");
    });
});

describe("ResetAdmin 只改密码（静态契约，无运行时依赖）", () => {
    const source = readFileSync(SOURCE, "utf8");

    test("INSERT 分支已删除：不再写 users.role（V89 已删该列）", () => {
        assert.ok(!/INSERT\s+INTO\s+users/i.test(source), "the INSERT branch must be gone");
        assert.ok(!/\brole\s*,/i.test(source), "no users.role column may be written");
        assert.ok(!/ck_users_role/.test(source));
    });

    test("用户行缺失时 fail-explicit：exit 3 + 可执行的指导文案", () => {
        assert.match(source, /EXIT_USER_MISSING\s*=\s*3/);
        assert.match(source, /System\.exit\(EXIT_USER_MISSING\)/);
        assert.match(source, /mise run dev:reset/);
        assert.match(source, /DataSeeder/);
    });

    test("三条输入通道都在源码里各就各位，且没有明文 argv 回显", () => {
        assert.match(source, new RegExp(`XIHE_RESET_ADMIN_PASSWORD`));
        assert.match(source, /--password-stdin/);
        assert.match(source, /warnDeprecatedArgv\(\)/);
        assert.ok(!/password-source = " \+ password/.test(source));
    });
});

describe("reset-admin.ps1 包装层（-Password 不再进 argv）", () => {
    const wrapper = readFileSync(join(REPO_ROOT, "packages", "xhkit", "src", "reset-admin.ps1"), "utf8");

    test("java 参数里没有 --password；wrapper 的 -Password 入口整条删除", () => {
        assert.ok(!wrapper.includes('"--password"'), "no --password may reach java argv any more");
        assert.ok(!/\[string\]\$Password/.test(wrapper), "param 块不得再声明 -Password");
        assert.ok(!/\$Password\b/.test(wrapper), "脚本体内不得再引用 $Password");
        assert.match(wrapper, /\$env:XIHE_RESET_ADMIN_PASSWORD = \$resolvedPassword/);
        assert.match(wrapper, /\[CmdletBinding\(\)\]/);
    });

    test("支持 -DryRun 透传（用于输入通道核对）", () => {
        assert.match(wrapper, /\[switch\]\$DryRun/);
        assert.match(wrapper, /\$javaArgs \+= "--dry-run"/);
    });

    test("dry-run 文案与 java 侧同词：wrapper 不出现 generated，且指向 not-provided", () => {
        assert.ok(!/\bgenerated\b/u.test(wrapper), "wrapper 不得再提 java 侧已不存在的 generated（要指就指 not-provided）");
        assert.match(wrapper, /上面 java 的 not-provided 只表示未传值/u);
        const java = readFileSync(SOURCE, "utf8");
        assert.match(java, /"not-provided/u, "java 侧必须仍产出 not-provided —— wrapper 的文案指向它");
        assert.ok(!/password-source = generated/u.test(java), "java 侧不得再产出 password-source = generated");
    });
});

const HAS_PWSH = spawnSync("pwsh", ["-NoProfile", "-Command", "exit 0"], { encoding: "utf8" }).status === 0;

describe("reset-admin.ps1 真进程：-Password 已被拒绝", { skip: HAS_PWSH ? false : "需要 pwsh" }, () => {
    test("传 -Password ⇒ 非 0 退出，且脚本体一步都没跑", () => {
        const r = spawnSync(
            "pwsh",
            ["-NoProfile", "-File", join(REPO_ROOT, "packages", "xhkit", "src", "reset-admin.ps1"), "-Password", SECRET, "-DryRun"],
            { encoding: "utf8", timeout: 60_000 },
        );
        const out = (r.stdout ?? "") + (r.stderr ?? "");
        assert.notEqual(r.status, 0, "-Password 必须被参数绑定拒绝");
        assert.match(out, /Password/);
        assert.ok(!out.includes("导出 maven classpath"), "拒绝必须早于任何副作用");
        assert.ok(!out.includes("password-source"), "拒绝必须早于 java 调用");
        assert.ok(!out.includes(SECRET), "值不得被回显");
    });
});
