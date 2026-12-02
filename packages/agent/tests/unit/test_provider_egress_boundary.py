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
PROVIDER_ENV = re.compile(r"(?:XIHE_)?(?:[A-Z0-9]+_)+API_KEY", re.I)


def python_violations(source: str, metadata: bool = False) -> list[str]:
    tree = ast.parse(source)
    metadata_nodes: set[int] = set()
    if metadata:
        for node in tree.body:
            if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
                if node.target.id == "PROVIDER_DEFAULTS":
                    for child in ast.walk(node.value):
                        if isinstance(child, ast.Dict):
                            for key, value in zip(child.keys, child.values, strict=True):
                                if isinstance(key, ast.Constant) and key.value == "api_base":
                                    if isinstance(value, ast.Constant) and isinstance(value.value, str):
                                        metadata_nodes.add(id(value))
    violations = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            if PROVIDER_ENV.search(node.value) or (PROVIDER_HOST.search(node.value) and id(node) not in metadata_nodes):
                violations.append(f"line {node.lineno}")
    return violations


def test_scanner_rejects_provider_host_and_key_literals():
    assert python_violations('url = "https://api.openai.com/v1"')
    assert python_violations('key = os.getenv("XIHE_DEEPSEEK_API_KEY")')
    assert not python_violations('url = "http://127.0.0.1/internal/v1/llm/dispatch"')


def test_agent_and_runtime_have_no_new_provider_direct_paths():
    issues = []
    agent = ROOT / "packages" / "agent" / "src"
    for path in agent.rglob("*.py"):
        for violation in python_violations(path.read_text(encoding="utf-8"), path.name == "provider_config.py"):
            issues.append(f"{path.relative_to(ROOT)}: {violation}")
    runtime = ROOT / "packages" / "runtime" / "src"
    for path in runtime.rglob("*.rs"):
        source = path.read_text(encoding="utf-8")
        source = re.split(r"#\[cfg\(test\)\]\s*mod\s+\w+\s*\{", source, maxsplit=1)[0]
        for number, line in enumerate(source.splitlines(), 1):
            if PROVIDER_HOST.search(line) or PROVIDER_ENV.search(line):
                issues.append(f"{path.relative_to(ROOT)}: line {number}")
    assert not issues, "Provider egress must go through CP:\n" + "\n".join(issues)
