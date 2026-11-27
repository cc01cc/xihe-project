"""task-1203: data-driven tokenizer choice, no litellm dependency."""

import pytest

from xihe_agent.llm.token_counter import TokenCounter, choose_encoding

# The same mixed CJK/ASCII sample the migration evidence was measured against.
TEXT = (
    "你是一个运行在本地工作区里的编码代理。请先阅读 AGENTS.md，然后按写域逐个修改文件，"
    "并在提交前跑受影响子集的测试。Do not bypass the lock. "
    "The quick brown fox jumps over the lazy dog. 1234567890 "
) * 4


@pytest.mark.parametrize(
    "model,expected_encoding",
    [
        ("gpt-4o", "o200k_base"),
        ("gpt-4o-mini", "o200k_base"),
        ("gpt-4.1", "o200k_base"),
        ("o3-mini", "o200k_base"),
        ("text-embedding-3-small", "o200k_base"),
        ("qwen-plus", "cl100k_base"),
        ("Qwen/Qwen2.5-7B", "cl100k_base"),
        ("anthropic/claude-3-5-sonnet-20241022", "cl100k_base"),
        ("claude-3-5-sonnet", "cl100k_base"),
        ("glm-4", "cl100k_base"),
        ("deepseek-chat", "cl100k_base"),
        (None, "cl100k_base"),
        ("", "cl100k_base"),
    ],
)
def test_choose_encoding_by_model_family(model, expected_encoding):
    assert choose_encoding(model) == expected_encoding


@pytest.mark.parametrize(
    "model,expected_tokens",
    [
        # OpenAI families: identical to what litellm reported (0% drift).
        ("gpt-4o", 244),
        ("gpt-4o-mini", 244),
        # Non-OpenAI families: litellm also used cl100k for these => 0% drift.
        ("qwen-plus", 304),
        ("anthropic/claude-3-5-sonnet-20241022", 304),
        ("text-embedding-3-small", 244),
        # Known deviation, accepted on purpose (see token_counter docstring):
        # litellm said 228, cl100k says 304 => +33%, safe-side (compresses earlier).
        ("deepseek-chat", 304),
    ],
)
def test_estimate_text_matches_the_measured_table(model, expected_tokens):
    assert TokenCounter(model=model).estimate_text(TEXT) == expected_tokens


def test_deepseek_deviation_is_documented_and_safe_side():
    deepseek = TokenCounter(model="deepseek-chat").estimate_text(TEXT)
    openai = TokenCounter(model="gpt-4o").estimate_text(TEXT)
    # The accepted deviation must over-estimate relative to the litellm reading.
    assert deepseek > 228, "deepseek must be counted conservatively, never under"
    assert deepseek >= openai
    from xihe_agent.llm import token_counter

    assert "33%" in (token_counter.__doc__ or ""), "the deviation must stay documented"


def test_tokenizer_ref_no_longer_imports_litellm():
    """The module must not import litellm at all (D-1953: no compat layer)."""
    import ast
    import inspect

    from xihe_agent.llm import token_counter

    tree = ast.parse(inspect.getsource(token_counter))
    imported = {
        alias.name.split(".")[0]
        for node in ast.walk(tree)
        if isinstance(node, (ast.Import, ast.ImportFrom))
        for alias in node.names
    } | {
        node.module.split(".")[0]
        for node in ast.walk(tree)
        if isinstance(node, ast.ImportFrom) and node.module
    }
    assert "litellm" not in imported


def test_estimate_messages_is_bounded_and_monotonic():
    short = TokenCounter(model="gpt-4o").estimate_messages(
        [{"role": "user", "content": "hi"}]
    )
    long = TokenCounter(model="gpt-4o").estimate_messages(
        [{"role": "user", "content": TEXT}]
    )
    assert 0 < short < long
