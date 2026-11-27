import pytest
from loguru import logger

from xihe_agent.security_defaults import collect_violations, enforce_security_defaults

_INSECURE_ENV = {
    "XIHE_CP_JWT_SECRET": "xihe-cp-jwt-secret-key-change-in-production",
    "XIHE_CP_API_TOKEN": "dev-token-not-secure",
    "XIHE_AGENT_API_TOKEN": "dev-token-not-secure",
    "XIHE_CP_OAUTH_ALLOW_DEV_KEY": "true",
    "XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY": "true",
    "XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY": "true",
}

_SECURE_ENV = {
    "XIHE_CP_JWT_SECRET": "a-real-random-secret",
    "XIHE_CP_API_TOKEN": "strong-service-token",
    "XIHE_AGENT_API_TOKEN": "strong-service-token",
    "XIHE_CP_OAUTH_ALLOW_DEV_KEY": "false",
    "XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY": "false",
    "XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY": "false",
    "XIHE_CP_OAUTH_ENCRYPTION_KEY": "base64-key",
    "XIHE_CP_PROVIDER_CREDENTIALS_KEY": "base64-key",
    "XIHE_CP_CREDENTIALS_KEY": "base64-key",
}

# task-1247 case D (decisive): prod + every other secret set + only the service tokens forgotten.
# Before the fix this produced violations=[] and resolved to the public dev token (fail-open).
_CASE_D_ENV = {
    "XIHE_ENV": "prod",
    "XIHE_CP_JWT_SECRET": "a-real-random-secret",
    "XIHE_CP_OAUTH_ALLOW_DEV_KEY": "false",
    "XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY": "false",
    "XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY": "false",
    "XIHE_CP_OAUTH_ENCRYPTION_KEY": "base64-key",
    "XIHE_CP_PROVIDER_CREDENTIALS_KEY": "base64-key",
    "XIHE_CP_CREDENTIALS_KEY": "base64-key",
}


def _token_violations(env):
    return [item for item in collect_violations(env) if item.startswith(("XIHE_CP_API_TOKEN", "XIHE_AGENT_API_TOKEN"))]


def test_prod_missing_service_token_refuses_to_start():
    """task-1247 正1: 缺失 token 在 prod 下必须判违规并拒绝启动，且点名两个变量。"""
    token = _token_violations(_CASE_D_ENV)
    assert any(item.startswith("XIHE_CP_API_TOKEN") for item in token), token
    assert any(item.startswith("XIHE_AGENT_API_TOKEN") for item in token), token
    with pytest.raises(SystemExit) as excinfo:
        enforce_security_defaults(_CASE_D_ENV)
    assert excinfo.value.code == 1


def test_prod_blank_service_token_is_a_violation():
    """task-1247 正2: 空串/纯空白与缺失同罪，文案要区分「缺失」与「dev 串在用」。"""
    env = {**_CASE_D_ENV, "XIHE_CP_API_TOKEN": "", "XIHE_AGENT_API_TOKEN": "   "}
    token = _token_violations(env)
    cp = next(item for item in token if item.startswith("XIHE_CP_API_TOKEN"))
    assert "required in prod" in cp, cp

    dev_env = {**_CASE_D_ENV, "XIHE_CP_API_TOKEN": "dev-token-not-secure"}
    cp_dev = next(item for item in _token_violations(dev_env) if item.startswith("XIHE_CP_API_TOKEN"))
    assert "dev token" in cp_dev, cp_dev


def test_dev_missing_service_token_only_warns():
    """task-1247 反1: dev 不被打断（不误伤本地开发）。

    `_CASE_D_ENV` 已经把其余 prod 必填密钥都设好；dev 下唯一可能的违规是 token，
    dev 语义是「只 WARN 不抛」，所以这里断言的是不抛，而不是「零违规」。
    """
    # 注意顺序：_CASE_D_ENV 里也带 XIHE_ENV="prod"，必须展开后再覆盖成 dev，
    # 否则字典字面量后写的键会盖掉前面的 dev（我第一次就是这么写错的）。
    # 断言「不抛」而不是断言返回值：dev 的契约是「只 WARN」，有违规时返回 True、
    # 无违规时返回 False，两者都合法（修复前后这条都过，它守的是不误伤）。
    assert isinstance(enforce_security_defaults({**_CASE_D_ENV, "XIHE_ENV": "dev"}), bool)


def test_collect_violations_flags_all_dangerous_defaults():
    violations = collect_violations(_INSECURE_ENV)
    # 6 explicit insecure values + 3 empty-required encryption keys
    assert len(violations) == 9


def test_prod_with_insecure_defaults_refuses_to_start():
    with pytest.raises(SystemExit) as excinfo:
        enforce_security_defaults({"XIHE_ENV": "prod", **_INSECURE_ENV})
    assert excinfo.value.code == 1


def test_prod_with_secure_values_start():
    assert enforce_security_defaults({"XIHE_ENV": "prod", **_SECURE_ENV}) is False


def test_unset_env_warns_but_does_not_fail(monkeypatch):
    messages: list[str] = []
    handler_id = logger.add(lambda message: messages.append(message), level="WARNING")
    try:
        assert enforce_security_defaults(_INSECURE_ENV) is True
        assert any("WARN only" in message for message in messages)
    finally:
        logger.remove(handler_id)


def test_explicit_dev_warns_but_does_not_fail():
    assert enforce_security_defaults({"XIHE_ENV": "dev", **_INSECURE_ENV}) is True


def test_credential_key_ring_satisfies_prod_requirement():
    violations = collect_violations({"XIHE_CP_CREDENTIALS_KEY_RING": '{"v1":"base64-key"}'})
    assert not any(item.startswith("XIHE_CP_CREDENTIALS_KEY") for item in violations)


def test_credential_dev_key_flag_is_flagged():
    violations = collect_violations(
        {"XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY": "true", "XIHE_CP_CREDENTIALS_KEY": "base64-key"}
    )
    assert any(item.startswith("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY") for item in violations)
