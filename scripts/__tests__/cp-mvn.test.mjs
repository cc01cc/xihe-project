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
import { existsSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const script = join(here, '..', 'cp-mvn.ps1')
const win = process.platform === 'win32'

function check(value) {
    const result = spawnSync(
        'pwsh',
        ['-NoProfile', '-File', script, '-CheckOnly', '-TargetDir', value],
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
