-- task-1411 批 B：配置域模型合并（C 方案，一域一页、条数不涨）。
--
-- 五个旧域收敛到两个：
--   llm-provider + context-policy + api-request-templates -> model-config
--   agent-runtime + agent-templates                       -> agent-config
--
-- 不留旧 domain 别名（D-1953：未发布阶段直接替换）。V1 受 check:migration-immutability
-- 约束，所以存量改写走这条新迁移，不改旧文件。
--
-- 守恒判据（卡面反证 4）：迁移前后按 (domain, key, layer) 计数一致；合并组内键名互不重叠，
-- 因此三张表的唯一约束（config: layer+scope+domain+key；config_locks: domain+key）不会撞。

UPDATE config
   SET domain = 'model-config'
 WHERE domain IN ('llm-provider', 'context-policy', 'api-request-templates');

UPDATE config
   SET domain = 'agent-config'
 WHERE domain IN ('agent-runtime', 'agent-templates');

UPDATE config_locks
   SET domain = 'model-config'
 WHERE domain IN ('llm-provider', 'context-policy', 'api-request-templates');

UPDATE config_locks
   SET domain = 'agent-config'
 WHERE domain IN ('agent-runtime', 'agent-templates');

UPDATE config_audit
   SET domain = 'model-config'
 WHERE domain IN ('llm-provider', 'context-policy', 'api-request-templates');

UPDATE config_audit
   SET domain = 'agent-config'
 WHERE domain IN ('agent-runtime', 'agent-templates');
