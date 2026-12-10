"""沙箱超时 compose 契约：Python 与网关只挂毫秒环境变量。

1. Python service 暴露 ``AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS``，不再挂秒键；
2. Gateway service 至少暴露 ``AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS``；
3. 两 service 的 ``_MILLIS`` 接同一个 outer env var；
4. compose 内置的毫秒默认值能通过 ``validate_max_task_timeout_binding``
   （只传毫秒、秒侧为 None）。
"""

from __future__ import annotations

import pathlib
import re

import pytest

try:
    import yaml  # type: ignore[import-untyped]
except ImportError:  # pragma: no cover - 仅在缺 pyyaml 时跳过
    yaml = None  # type: ignore[assignment]


REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
COMPOSE_PATH = REPO_ROOT / "docker-compose.yml"

_SECONDS_ENV = "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS"
_MILLIS_ENV = "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS"

_ENV_PATTERN = re.compile(r"^\$\{([A-Z0-9_]+)(?::-(.*))?\}$")


def _parse_env_var(spec: str) -> tuple[str | None, str | None]:
    if not isinstance(spec, str):
        return (None, None)
    match = _ENV_PATTERN.match(spec.strip())
    if match:
        var = match.group(1)
        default = match.group(2)
        return (var, default)
    return (None, spec)


@pytest.fixture(scope="module")
def compose_services():
    if yaml is None:
        pytest.skip("pyyaml 未安装,跳过 compose 契约测试")
    if not COMPOSE_PATH.exists():
        pytest.skip(f"compose 文件不存在: {COMPOSE_PATH}")
    with COMPOSE_PATH.open("r", encoding="utf-8") as fp:
        compose = yaml.safe_load(fp)
    return compose["services"]


def test_python_service_has_millis_timeout_env_only(compose_services):
    env = compose_services["python-sandbox-service"]["environment"]
    assert _MILLIS_ENV in env, f"Python service 缺 {_MILLIS_ENV}"
    assert _SECONDS_ENV not in env, f"Python service 不应再挂 {_SECONDS_ENV}"


def test_gateway_service_has_canonical_timeout_millis(compose_services):
    env = compose_services["python-sandbox-gateway-service"]["environment"]
    assert _MILLIS_ENV in env, f"Gateway service 缺 {_MILLIS_ENV}"


def test_millis_substitution_source_identical(compose_services):
    py_env = compose_services["python-sandbox-service"]["environment"]
    gw_env = compose_services["python-sandbox-gateway-service"]["environment"]

    py_var, _ = _parse_env_var(py_env[_MILLIS_ENV])
    gw_var, _ = _parse_env_var(gw_env[_MILLIS_ENV])

    assert py_var == _MILLIS_ENV, f"Python _MILLIS 接的不是 {_MILLIS_ENV}: {py_var}"
    assert gw_var == _MILLIS_ENV, f"Gateway _MILLIS 接的不是 {_MILLIS_ENV}: {gw_var}"


def test_default_millis_passes_binding_seam(compose_services):
    from app.config import validate_max_task_timeout_binding

    env = compose_services["python-sandbox-service"]["environment"]
    _, millis_default = _parse_env_var(env[_MILLIS_ENV])

    assert millis_default is not None, "Python MILLIS 必须有默认值"
    effective = validate_max_task_timeout_binding(None, millis_default)
    assert effective > 0, f"默认值不能通过 binding 缝或非正: effective={effective}"
    assert abs(effective * 1000 - int(millis_default)) < 1e-9
