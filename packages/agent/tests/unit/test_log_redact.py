from collections import namedtuple

from loguru import logger

from xihe_agent.log_redact import REDACTED, patch_record, redact_text, redact_value


def test_redact_text_bearer_and_jwt():
    text = "call failed with Bearer sk-live-1234567890abcdef"
    assert "sk-live" not in redact_text(text)
    assert REDACTED in redact_text(text)

    jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.dGVzdHNpZw"
    assert jwt not in redact_text(f"token={jwt}")


def test_redact_value_sensitive_keys():
    data = {
        "token": "secret-token-value",
        "nested": {"authorization": "Bearer abc.def.ghi", "keep": "visible"},
        "list": [{"refresh_token": "refresh-secret"}],
    }
    result = redact_value(data)
    assert result["token"] == REDACTED
    assert result["nested"]["authorization"] == REDACTED
    assert result["nested"]["keep"] == "visible"
    assert result["list"][0]["refresh_token"] == REDACTED


def test_patch_record_redacts_message_and_extra():
    record = {
        "message": "exchange failed for Bearer hunter2secret",
        "extra": {"api_key": "ak-secret", "note": "ok"},
    }
    patch_record(record)
    assert "hunter2secret" not in record["message"]
    assert record["extra"]["api_key"] == REDACTED
    assert record["extra"]["note"] == "ok"


def test_loguru_patcher_applies_to_sinks(tmp_path):
    sink = tmp_path / "agent.log"
    logger.configure(patcher=patch_record)
    handler_id = logger.add(sink, serialize=True, level="DEBUG")
    try:
        logger.info("stored refresh token Bearer tok-abc123def456")
    finally:
        logger.remove(handler_id)
    content = sink.read_text(encoding="utf-8")
    assert "tok-abc123def456" not in content
    assert REDACTED in content


def test_patch_record_covers_template_field():
    """loguru 0.8.0 adds ``record["template"]`` (the unformatted message). A patcher
    written against 0.7.3 only rewrites ``message`` and leaves ``template`` intact, so the
    credential survives in the serialized record. The patcher must cover it too."""
    record = {"message": "ok", "template": "call failed Bearer tok-abc123def456"}
    patch_record(record)
    assert "tok-abc123def456" not in record["template"]
    assert REDACTED in record["template"]


def test_patch_record_preserves_namedtuple_attribute_access():
    """The record carries namedtuple-like values such as ``exception``/``file``/``level``.
    A blind recursive rebuild would turn them into plain tuples and break loguru's
    attribute access (``record["exception"].type``). The type-driven patcher must leave
    them as objects."""
    RecordException = namedtuple("RecordException", "type value traceback")
    exc = RecordException(ValueError, "boom", None)
    record = {"message": "ok", "exception": exc}

    patch_record(record)

    assert record["exception"].type is ValueError
    assert record["exception"].value == "boom"


def test_loguru_template_fstring_carrier_does_not_leak(tmp_path):
    """End-to-end serialize=True at the production level. When the call site pre-formats
    (f-string / bare positional), loguru stores the interpolated text in ``template``; that
    is the 0.8.0 channel this fix closes. Assert against the *whole file*, not just
    ``record["message"]``."""
    sink = tmp_path / "agent.log"
    logger.configure(patcher=patch_record)
    handler_id = logger.add(sink, serialize=True, level="INFO")
    try:
        jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.dGVzdHNpZw"
        logger.warning(f"upstream rejected {jwt}")
    finally:
        logger.remove(handler_id)
    content = sink.read_text(encoding="utf-8")
    assert jwt not in content
    assert REDACTED in content


def test_loguru_brace_placeholder_leaves_template_clean(tmp_path):
    """Brace-style ``logger.info("... {}", value)`` stores the *format string* in
    ``template`` (no secret), so it is safe even pre-fix; this test pins that the fix does
    not corrupt the placeholder. 0.7.3 has no ``template`` key, so the placeholder check is
    conditional on the field being present."""
    sink = tmp_path / "agent.log"
    logger.configure(patcher=patch_record)
    handler_id = logger.add(sink, serialize=True, level="INFO")
    try:
        logger.info("stored refresh token {}", "Bearer tok-abc123def456")
    finally:
        logger.remove(handler_id)
    content = sink.read_text(encoding="utf-8")
    assert "tok-abc123def456" not in content
    if '"template"' in content:
        assert "stored refresh token {}" in content
