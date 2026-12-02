# auth-policy 跨语言 fixtures

本目录冻结 Java、Go、MoonBit 可共读的认证/策略输入与结果。
它只定义契约样例，不复制生产实现，也不引入第二套权限源。

## 文件

| 文件 | 内容 |
| --- | --- |
| `manifest.json` | 版本、读取约定、覆盖矩阵、已知差集 |
| `jwt-vectors.json` | access/refresh JWT 正例、拒绝与时钟边界 |
| `bcrypt-vectors.json` | 固定密码/哈希、cost、坏 hash、长度边界 |
| `atom-decisions.json` | action atom、capability atom、层级求交、canonical JSON |
| `verify.mjs` | 无第三方依赖的 Node 自检与覆盖检查 |

## 读取约定

- 文件编码 UTF-8，JSON 遵循 RFC 8259。
- 重复对象键、未知字段、重复 case id 都是错误，不得静默取最后一个值。
- case 的 `reason` 是诊断标签，不是 HTTP problem code。
- access token 拒绝统一映射 `401 AUTHORIZATION_REQUIRED`；refresh 拒绝沿用既有 401 形态。
- `timeMode=fixed` 的 JWT case 用 `evaluationClock.epochSecond` 求值。
- `timeMode=relative` 的 JWT case 用实现执行时刻求值；声明的偏移量保证裁决与墙钟无关。
- 不允许增加 clock skew；当前 Java 解析器使用零 skew。
- 任何语义变化或新增 conformance case 都必须提升 `version`。
- 同一个 case id 不得改指另一组输入；新增输入使用新 id。

canonical JSON 规则以 `manifest.json` 的 `readContract.canonicalJson` 为准。
`atom-decisions.json` 的 `atom.canonical.stable` 同时给出预期 JSON 与 SHA-256。

## 语言实现约定

实现只消费 fixture，不反读 Java 测试代码。

1. 读取 `manifest.json` 的 `version` 与 `files`，版本不匹配时显式失败。
2. 按 `gate` 分派 case；未知 `gate` 或未知字段一律失败。
3. JWT 只接受与现有 XH 相同的签名算法族；`alg=none`、错误密钥、`HS512` 都拒绝。
4. access token 必须检查 `sub` 是 UUID、用户行存在且 `ACTIVE`、`deleted_at` 为空、`tv` 等于 `users.token_version`。
5. refresh token 必须检查签名、`type=refresh`、用户行可用、`sv` 等于 `users.session_version`。
6. Atom 求值按 `(actionClass, resource)` 的全路径合取；任一级缺一对即 deny。
7. capability atom 不是 action atom，不得写入 grants。
8. `credential_use` 等凭据原子的 resource 只接受 `credential:*` 或 `credential:<uuid>`。

## 运行

Node 自检（无第三方依赖）：

```powershell
node spec/fixtures/auth-policy/verify.mjs
```

Java 对照（Control Plane 测试栈）：

```powershell
cd packages/control-plane
mvn -o -q test -Dtest=AuthPolicyFixtureContractTest
```

## 已知差集

`manifest.json` 的 `knownGaps` 是当前实现事实，不是目标态背书。

- `iss`/`aud` 未校验。
- `exp` 缺失时解析器仍接受。
- BCrypt `encode` 拒绝超过 72 字节，但 `matches` 仍按 bcrypt 历史行为截断。

这些差集不阻止 fixture 作为当前 parity 基线使用。
改变其中任一条都属于契约变更，必须同批改 Java、Node 与后续语言实现。

## 边界

- 不新增生产 DB schema、Flyway 或运行时表。
- 不引入工作流引擎、动态脚本 Hook 或插件沙箱。
- 不把 fixture 当权限源；生产判定仍以 CP 的 atom/grant/lease 为准。
- 不存真实凭据；所有密码、UUID 与密钥均为测试值。
