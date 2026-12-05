#!/usr/bin/env node
/**
 * task-1754：`cp-mvn.ps1` 的 `xihe.target.dir` 前置校验回归。
 *
 * 反证覆盖：
 *   A 合法值（正斜杠绝对路径 / 单段相对后缀）⇒ exit 0；
 *   B Git Bash 反斜杠写法 ⇒ exit 1，且错误文案说明正确写法；
 *   C 被转义成 `H:` + 私用区字符的值 ⇒ exit 1；
 *   D 多段相对路径与第二个冒号 ⇒ exit 1。
 *
 * 只调用 `-CheckOnly`，不启动 Maven、不创建构建目录。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const script = join(here, '..', 'cp-mvn.ps1')
const win = process.platform === 'win32'

function check(value, extra = []) {
    // The value's own backslashes/private-use characters are the test data; do not let
    // PowerShell's native argument normalizer rewrite them before cp-mvn can inspect them.
    const result = spawnSync(
        'pwsh',
        ['-NoProfile', '-Command', `& '${script}' -CheckOnly -TargetDir '${value}' ${extra.map((arg) => `'${arg}'`).join(' ')}`],
        { encoding: 'utf8' },
    )
    return {
        status: result.status,
        stdout: result.stdout ?? '',
        stderr: result.stderr ?? '',
        error: result.error,
    }
}

test('cp-mvn: 合法值与非法值的前置校验（Windows）', { skip: !win }, () => {
    const legal = ['C:/zeotmp/cp-build-a', 'target-lane', '/tmp/cp-build', 'target-with.dots']
    for (const value of legal) {
        const result = check(value)
        assert.equal(result.status, 0, `${value}: ${result.stderr}`)
        assert.match(result.stdout, /校验通过/u)
    }

    const illegal = [
        ['H:\\zeotmp\\cp-build-a', /反斜杠/u],
        [`H:${String.fromCodePoint(0xf03a)}/zeotmp/x`, /私用区|控制字符/u],
        ['H:', /单段|单段相对后缀/u],
        ['a/b', /单段/u],
        ['../x', /单段/u],
        ['C:/x:y', /冒号/u],
        [`C:/x${String.fromCodePoint(0x01)}`, /私用区|控制字符/u],
    ]
    for (const [value, reason] of illegal) {
        const result = check(value)
        assert.equal(result.status, 1, `${value}: expected exit 1`)
        assert.match(result.stderr, reason)
        assert.match(result.stderr, /正确写法示例/u)
    }

    const empty = check('')
    assert.equal(empty.status, 1, 'empty: expected exit 1')
    assert.match(empty.stderr, /缺少 -TargetDir|值为空/u)
})

test('cp-mvn: 直接 -Dxihe.target.dir 参数也必须走同一道护栏', { skip: !win }, () => {
    // The defect's original shape was `mvn -Dxihe.target.dir=H:\zeotmp\x validate`, so the
    // wrapper's positional `$args` path (not just `-TargetDir`) must reject it before Maven.
    const illegal = check('C:/zeotmp/cp-build-a', ['-Dxihe.target.dir=H:\\zeotmp\\x', 'validate'])
    assert.equal(illegal.status, 1, illegal.stderr)
    assert.match(illegal.stderr, /反斜杠/u)
    assert.match(illegal.stderr, /正确写法示例/u)

    // A second, legal target-dir must also fail: the wrapper owns -TargetDir in the final argv,
    // so allowing both would make Maven pick an unaccounted-for source.
    const duplicate = check('C:/zeotmp/cp-build-a', ['-Dxihe.target.dir=C:/zeotmp/cp-build-b', 'validate'])
    assert.equal(duplicate.status, 1, duplicate.stderr)
    assert.match(duplicate.stderr, /重复/u)

    const passthrough = check('C:/zeotmp/cp-build-a', ['-DskipTests', 'validate'])
    assert.equal(passthrough.status, 0, passthrough.stderr)
    assert.match(passthrough.stdout, /校验通过/u)
})

test('cp-mvn: 裸 mvn validate 对非法值先失败且不建仓库目录', { skip: !win }, () => {
    const repo = join(here, '..', '..', 'packages', 'control-plane')
    const targetName = `task-1754-${String(Math.random()).slice(2, 10)}`
    const illegal = `H:\\zeotmp\\${targetName}`
    const result = spawnSync(
        'cmd.exe',
        ['/d', '/s', '/c', 'mvn', '-o', '-q', `-Dxihe.target.dir=${illegal}`, 'validate'],
        { cwd: repo, encoding: 'utf8', windowsVerbatimArguments: true },
    )
    const repositoryDirectory = join(
        repo,
        'packages',
        'control-plane',
        `H${String.fromCodePoint(0xf03a)}`,
    )
    assert.equal(result.status, 1, `expected mvn validate to fail: ${result.stderr}`)
    assert.match(result.stderr || result.stdout, /xihe\.target\.dir|enforcer/i)
    assert.equal(existsSync(repositoryDirectory), false)
    assert.equal(existsSync(join(repo, 'packages', 'control-plane', targetName)), false)
})

test('cp-mvn: Testcontainers 使用活动 Docker context 的环境策略', { skip: !win }, () => {
    const fakeMvnDir = join(here, '..', '..', '.tmp', `cp-mvn-env-${String(Math.random()).slice(2, 10)}`)
    const fakeMvn = join(fakeMvnDir, 'mvn.cmd')
    const envOutput = join(fakeMvnDir, 'env.txt')
    mkdirSync(fakeMvnDir, { recursive: true })
    writeFileSync(
        fakeMvn,
        [
            '@echo off',
            '> "%CP_MVN_ENV_OUTPUT%" echo strategy=%TESTCONTAINERS_DOCKER_CLIENT_STRATEGY%',
            '>> "%CP_MVN_ENV_OUTPUT%" echo host=%DOCKER_HOST%',
            'exit /b 0',
            '',
        ].join('\r\n'),
    )

    const result = spawnSync(
        'pwsh',
        [
            '-NoProfile',
            '-Command',
            [
                `$env:PATH='${fakeMvnDir.replace(/\\/g, '/')};' + $env:PATH`,
                `$env:CP_MVN_ENV_OUTPUT='${envOutput.replace(/\\/g, '/')}'`,
                `$env:TESTCONTAINERS_DOCKER_CLIENT_STRATEGY=''`,
                `$env:DOCKER_HOST=''`,
                `& '${script}' -TargetDir 'C:/zeotmp/cp-build-env-probe' test`,
            ].join('; '),
        ],
        { encoding: 'utf8' },
    )

    assert.equal(result.status, 0, result.stderr || result.stdout)
    const output = readFileSync(envOutput, 'utf8')
    assert.match(output, /strategy=org\.testcontainers\.dockerclient\.EnvironmentAndSystemPropertyClientProviderStrategy/u)
    assert.match(output, /host=npipe:\/\/\/\/\.\/pipe\/(?:docker_engine|dockerDesktopLinuxEngine)/u)
    rmSync(fakeMvnDir, { recursive: true, force: true })
})
