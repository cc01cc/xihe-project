import ast
import json
import re
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[4]


def catalog_hosts(node: object) -> set[str]:
    if isinstance(node, list):
        return set().union(*(catalog_hosts(item) for item in node))
    if isinstance(node, dict):
        hosts = set().union(*(catalog_hosts(value) for value in node.values()))
        base = node.get("defaultBaseUrl")
        if isinstance(base, str):
            parsed = urlsplit(base)
            if parsed.scheme == "https" and parsed.hostname:
                hosts.add(parsed.hostname)
        return hosts
    return set()


CATALOG = ROOT / "packages/control-plane/src/main/resources/provider-catalog/providers.json"
HOSTS = catalog_hosts(json.loads(CATALOG.read_text(encoding="utf-8")))
PROVIDER_HOST = re.compile("|".join(re.escape(host) for host in sorted(HOSTS)), re.I)
PROVIDER_ENV = re.compile(r"(?:XIHE_)?(?:[A-Z0-9]+_)+(?:API_KEY|API_BASE)", re.I)
PROVIDER_SDKS = frozenset({"openai", "anthropic", "dashscope", "cohere"})
RUST_TEST_FILE = re.compile(r"(^|/)(tests[^/]*|[^/]*_tests[^/]*)\.rs$")


def python_violations(source: str) -> list[str]:
    tree = ast.parse(source)
    violations = []
    for node in ast.walk(tree):
        if (
            isinstance(node, ast.Constant)
            and isinstance(node.value, str)
            and (PROVIDER_ENV.search(node.value) or PROVIDER_HOST.search(node.value))
        ):
            violations.append(f"line {node.lineno}")
        if isinstance(node, ast.Import):
            for alias in node.names:
                if alias.name.split(".", 1)[0].lower() in PROVIDER_SDKS:
                    violations.append(f"line {node.lineno}")
        if (
            isinstance(node, ast.ImportFrom)
            and node.module is not None
            and node.module.split(".", 1)[0].lower() in PROVIDER_SDKS
        ):
            violations.append(f"line {node.lineno}")
    return violations


def test_scanner_rejects_provider_host_and_key_literals():
    assert python_violations('url = "https://api.openai.com/v1"')
    assert python_violations('key = os.getenv("XIHE_DEEPSEEK_API_KEY")')
    assert python_violations('base = os.getenv("XIHE_API_BASE")')
    assert python_violations("import openai")
    assert not python_violations('url = "http://127.0.0.1/internal/v1/llm/dispatch"')


def test_agent_and_runtime_have_no_new_provider_direct_paths():
    issues = []
    agent = ROOT / "packages" / "agent" / "src"
    for path in agent.rglob("*.py"):
        for violation in python_violations(path.read_text(encoding="utf-8")):
            issues.append(f"{path.relative_to(ROOT)}: {violation}")
    runtime = ROOT / "packages" / "runtime" / "src"
    for path in runtime.rglob("*.rs"):
        if RUST_TEST_FILE.search(path.relative_to(runtime).as_posix()):
            continue
        source = path.read_text(encoding="utf-8")
        source = re.split(r"#\[cfg\(test\)\]\s*mod\s+\w+\s*\{", source, maxsplit=1)[0]
        for number, line in enumerate(source.splitlines(), 1):
            if PROVIDER_HOST.search(line) or PROVIDER_ENV.search(line):
                issues.append(f"{path.relative_to(ROOT)}: line {number}")
    assert not issues, "Provider egress must go through CP:\n" + "\n".join(issues)
