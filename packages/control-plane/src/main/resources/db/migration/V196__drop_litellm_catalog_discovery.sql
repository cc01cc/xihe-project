-- task-1422: 删除死选项 litellm-catalog（provider_connections.model_discovery 的第三值）。
--
-- 为什么走「新迁移」而不是直接改 V1（D-1953 的乙路径）：
--   `node scripts/check-migration-immutability.mjs` 实测 `published=187`（V1 已在 develop 发布，
--   改动即被门判红）。D-1953 的甲（未发布不留兼容层）只适用于尚未发布的迁移；V1 已发布，
--   所以这里保留 V1 原样，用新迁移重建约束。判定读数见证据目录。
--
-- 存量处置：本项目尚未发布、无真实存量；若测试库/夹具里存在该值，统一改写为 'remote-models' ——
--   该值是唯一真正能产出模型列表的路径，而 litellm-catalog 从无后端实现（选了就是死路）。
--   改写后语义「更接近用户本意」，且不引入第三值。
--
-- 回滚（如需）：把 'litellm-catalog' 加回 CHECK 即可；数据无需回退，因为 'remote-models' 本身合法，
--   且已经不再有代码写入被删的值。

UPDATE provider_connections
   SET model_discovery = 'remote-models'
 WHERE model_discovery = 'litellm-catalog';

ALTER TABLE provider_connections
    DROP CONSTRAINT IF EXISTS ck_provider_connection_discovery;

ALTER TABLE provider_connections
    ADD CONSTRAINT ck_provider_connection_discovery
    CHECK (model_discovery IN ('remote-models', 'curated', 'manual'));
