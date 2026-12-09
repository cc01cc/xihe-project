-- task-2184: provider egress is an instance-level runtime config domain.
--
-- Before this migration the provider allowlist came only from deployment env parsed once at
-- construction, so an administrator could not connect a loopback gateway (Magpie) or a private
-- OpenAI-compatible endpoint without editing env and restarting CP. These keys make the product
-- entry point DB-backed while retaining env as an explicit deployment override.
--
-- allowedHosts is a string rather than an array because the settings UI generic form renders
-- strings; the value is a comma-separated list parsed by OutboundUrlPolicy. An empty value is an
-- explicit fail-closed state, never allow-all. All three keys are instance-only and lockable.

-- The seed is the MVP public provider set: the options exposed by the provider catalog that have
-- a stable public endpoint. It is a DB default, not an implicit allow-all; an instance admin can
-- replace it, and an empty stored value remains fail-closed.
INSERT INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only
) VALUES
    ('provider-egress.allowedHosts', 'string',
        '"https://api.deepseek.com:443,https://api.openai.com:443,https://api.anthropic.com:443,https://dashscope.aliyuncs.com:443,https://open.bigmodel.cn:443,https://ark.cn-beijing.volces.com:443,https://generativelanguage.googleapis.com:443,https://openrouter.ai:443,https://api.moonshot.cn:443,https://api.minimax.cn:443,https://api.x.ai:443,https://api.groq.com:443,https://api.mistral.ai:443,https://api.cohere.ai:443,https://api.together.xyz:443,https://api.fireworks.ai:443,https://opencode.ai:443",https://api.xiaomimimo.com:443,https://api.baichuan-ai.com:443,https://api.lingyiwanwu.com:443'::jsonb,
        '{"mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('provider-egress.allowLoopback', 'bool', 'false'::jsonb,
        '{"mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false),
    ('provider-egress.allowPrivate', 'bool', 'false'::jsonb,
        '{"mode":"reject"}'::jsonb,
        ARRAY['instance'], true, false);
