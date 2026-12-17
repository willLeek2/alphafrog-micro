"""embedder.get_embeddings 的单元测试。

不依赖真实 OpenRouter / Fireworks / 任何外部服务。
通过 monkey-patch embedder.httpx.post 替换成 canned 响应,
验证 embedder 拼的 URL / headers / payload 正确, 响应解析与 index 排序也对。

覆盖矩阵（与 ccmax review S1 一致）：
  1. OpenRouter + provider.order      → payload 含 provider.order
  2. Fireworks   + provider.order 误配 → payload 不含 provider（endpoint 校验拦截）
  3. 无 provider.order                  → payload 不含 provider 字段
  4. dim=0                              → payload 不含 dimensions 字段
  5. 基本 URL / headers / payload 字段
  6. 空 texts 立即返回，不调 API
  7. 响应按 index 排序
  8. base_url 末尾 / 归一化
2026-12-17 限流故障修复新增：
  9.  分批发送（130 条 / batch=64 → 3 次请求，拼接无错位）
  10. 环境变量解析（批次大小 / 重试次数 / 超时，默认值与非法回退）
  11. 重试（429/5xx/传输超时，指数退避 + Retry-After；重试用尽；4xx 不重试）
  12. 结果数量与输入不符 → RuntimeError
"""
import os
import sys
from typing import Any, Dict, List, Optional

import httpx
import pytest

# 把 rag_ingestion 目录加入 path，允许 import 同包模块
_RAG_DIR = os.path.dirname(os.path.abspath(__file__))
if _RAG_DIR not in sys.path:
    sys.path.insert(0, _RAG_DIR)

import embedder as embedder_mod
from embedder import get_embeddings
from config import Config


# ── 假响应工具 ───────────────────────────────────────────────


class _FakeResponse:
    def __init__(self, status_code: int, body: Any,
                 headers: Optional[Dict[str, str]] = None):
        self.status_code = status_code
        self._body = body
        self.headers = headers or {}

    def json(self):
        return self._body

    def raise_for_status(self):
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}")


class _RecorderPost:
    """模拟 embedder.httpx.post，记录每次调用的 (url, json, headers, timeout).

    response 传单个 _FakeResponse 时每次都返回它；
    传 list 时按顺序依次返回（列表元素也可以是 httpx 异常实例，
    表示该次请求直接抛异常，用来模拟连接/读超时）。
    """

    def __init__(self, response):
        self._queue = list(response) if isinstance(response, list) else None
        self._single = None if isinstance(response, list) else response
        self.calls: List[Dict[str, Any]] = []

    def __call__(self, url, json=None, headers=None, timeout=None, **kwargs):
        self.calls.append({
            "url": url,
            "json": json,
            "headers": headers or {},
            "timeout": timeout,
        })
        item = self._queue.pop(0) if self._queue is not None else self._single
        if isinstance(item, Exception):
            raise item
        return item


def _make_config(base_url: str = "https://openrouter.ai/api/v1",
                 model: str = "openai/text-embedding-3-small",
                 dim: int = 1024,
                 provider_order: list = None,
                 embedding_batch_size: int = 64,
                 embedding_max_retries: int = 4,
                 embedding_timeout_seconds: int = 120) -> Config:
    return Config(
        service_base_url="http://localhost:8090",
        jina_api_key="",
        embedding_base_url=base_url,
        embedding_api_key="ek_test",
        embedding_model=model,
        embedding_dim=dim,
        login_username="admin",
        login_password="password",
        embedding_provider_order=provider_order if provider_order is not None else [],
        embedding_batch_size=embedding_batch_size,
        embedding_max_retries=embedding_max_retries,
        embedding_timeout_seconds=embedding_timeout_seconds,
    )


def _patched_embedder(monkeypatch, response: _FakeResponse):
    rec = _RecorderPost(response)
    monkeypatch.setattr(embedder_mod.httpx, "post", rec)
    return rec


def _ok_response(*dims_or_vectors):
    """构造 OpenAI 兼容的 {data: [{index, embedding}, ...]} 响应。

    dims_or_vectors 是 (index, vector) 元组, 故意打乱顺序测排序。
    """
    return {
        "data": [
            {"index": idx, "embedding": vec}
            for idx, vec in dims_or_vectors
        ]
    }


# ── 1. OpenRouter + provider.order 触发 ──────────────────────


def test_openrouter_with_provider_order_sends_provider_payload(monkeypatch):
    cfg = _make_config(provider_order=["openai", "azure"])
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.1, 0.2]))))

    out = get_embeddings(["hello"], cfg)

    assert out == [[0.1, 0.2]]
    assert len(rec.calls) == 1
    payload = rec.calls[0]["json"]
    assert payload["provider"] == {"order": ["openai", "azure"]}
    assert payload["model"] == "openai/text-embedding-3-small"
    assert payload["input"] == ["hello"]


# ── 2. Fireworks + provider.order 误配 → M1 修了才过 ─────────


def test_fireworks_with_provider_order_omits_provider_payload(monkeypatch):
    """Fireworks endpoint + provider.order 误配 → payload 不应含 provider 字段。

    这条是 M1（endpoint 校验）的关键回归保护。
    """
    cfg = _make_config(
        base_url="https://api.fireworks.ai/inference/v1",
        model="nomic-ai/nomic-embed-text-v1.5",
        dim=768,
        provider_order=["openai", "azure"],  # 用户照抄 OpenRouter 例子忘了删
    )
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.3]))))

    out = get_embeddings(["x"], cfg)

    assert out == [[0.3]]
    payload = rec.calls[0]["json"]
    assert "provider" not in payload, (
        "Fireworks endpoint 不应发送 provider.order 字段 "
        f"(实际 payload: {payload})"
    )


# ── 3. 未声明 provider.order ─────────────────────────────────


def test_no_provider_order_omits_provider_payload(monkeypatch):
    cfg = _make_config(provider_order=[])
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.5]))))

    get_embeddings(["x"], cfg)

    assert "provider" not in rec.calls[0]["json"]


# ── 4. dim=0 → 不发送 dimensions 字段 ───────────────────────


def test_dim_zero_omits_dimensions_field(monkeypatch):
    cfg = _make_config(dim=0)
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.5]))))

    get_embeddings(["x"], cfg)

    assert "dimensions" not in rec.calls[0]["json"]


def test_dim_positive_sends_dimensions_field(monkeypatch):
    cfg = _make_config(dim=768)
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.5]))))

    get_embeddings(["x"], cfg)

    assert rec.calls[0]["json"]["dimensions"] == 768


# ── 5. 基本 URL / headers / payload 字段 ─────────────────────


def test_basic_url_headers_and_payload(monkeypatch):
    cfg = _make_config()
    # 2 条 input 必须回 2 条向量（数量校验会核对），顺序故意打乱验证批内排序
    rec = _patched_embedder(
        monkeypatch, _FakeResponse(200, _ok_response((1, [0.2]), (0, [0.1])))
    )

    get_embeddings(["a", "b"], cfg)

    call = rec.calls[0]
    assert call["url"] == "https://openrouter.ai/api/v1/embeddings"
    assert call["headers"]["Authorization"] == "Bearer ek_test"
    assert call["headers"]["Content-Type"] == "application/json"
    assert call["timeout"] == 120.0, "默认单次请求超时应为 120 秒"
    assert call["json"]["input"] == ["a", "b"]


# ── 6. 空 texts 立即返回 ────────────────────────────────────


def test_empty_texts_returns_immediately(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response()))

    out = get_embeddings([], cfg)

    assert out == []
    assert rec.calls == [], "空 texts 不应触发 HTTP 请求"


# ── 7. 响应按 index 排序 ────────────────────────────────────


def test_response_sorted_by_index(monkeypatch):
    """服务端可能乱序返回，embedder 应按 index 排序。"""
    body = {
        "data": [
            {"index": 2, "embedding": [0.3]},
            {"index": 0, "embedding": [0.1]},
            {"index": 1, "embedding": [0.2]},
        ]
    }
    cfg = _make_config()
    _patched_embedder(monkeypatch, _FakeResponse(200, body))

    out = get_embeddings(["a", "b", "c"], cfg)

    assert out == [[0.1], [0.2], [0.3]]


# ── 8. base_url 末尾 / 归一化 ───────────────────────────────


def test_base_url_trailing_slash_normalized(monkeypatch):
    cfg = _make_config(base_url="https://openrouter.ai/api/v1/")
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.5]))))

    get_embeddings(["x"], cfg)

    # 不应出现 //embeddings（双斜杠）
    assert rec.calls[0]["url"] == "https://openrouter.ai/api/v1/embeddings"


# ── 9. 分批发送 ─────────────────────────────────────────────


def _text_number(text: str) -> float:
    """文本 "t37" → 37.0，让向量能和输入一一对应，用来检查拼接没有错位。"""
    return float(text[1:])


class _BatchEchoPost:
    """按请求 input 逐条回显向量（embedding=[文本编号]），模拟真实服务端。

    每批是独立请求，响应里的 index 从 0 重新计数（OpenAI 兼容 API 的行为），
    各批之间靠 embedder 按请求顺序拼接。
    """

    def __init__(self):
        self.calls: List[Dict[str, Any]] = []

    def __call__(self, url, json=None, headers=None, timeout=None, **kwargs):
        self.calls.append({"json": json, "timeout": timeout})
        input_texts = json["input"]
        body = {
            "data": [
                {"index": i, "embedding": [_text_number(t)]}
                for i, t in enumerate(input_texts)
            ]
        }
        return _FakeResponse(200, body)


def test_batching_130_texts_makes_three_requests_in_input_order(monkeypatch):
    monkeypatch.delenv("EMBEDDING_BATCH_SIZE", raising=False)
    cfg = _make_config(embedding_batch_size=64)
    rec = _BatchEchoPost()
    monkeypatch.setattr(embedder_mod.httpx, "post", rec)

    texts = [f"t{i}" for i in range(130)]
    out = get_embeddings(texts, cfg)

    # 恰好 3 次请求，各批 input 长度 64/64/2，且是原列表的连续切片
    assert len(rec.calls) == 3
    assert [len(c["json"]["input"]) for c in rec.calls] == [64, 64, 2]
    assert rec.calls[0]["json"]["input"] == texts[0:64]
    assert rec.calls[1]["json"]["input"] == texts[64:128]
    assert rec.calls[2]["json"]["input"] == texts[128:130]

    # 拼接结果与输入一一对应（批次顺序 + 批内 index 排序都不能错位）
    assert out == [[float(i)] for i in range(130)]


# ── 10. 环境变量解析（批次大小 / 重试次数 / 超时） ────────────


def test_config_env_defaults_and_fallbacks(monkeypatch):
    from config import load_config

    monkeypatch.setenv("EMBEDDING_API_KEY", "ek_test")
    for var in ("EMBEDDING_BATCH_SIZE", "EMBEDDING_MAX_RETRIES",
                "EMBEDDING_TIMEOUT_SECONDS"):
        monkeypatch.delenv(var, raising=False)

    # 不设环境变量 → 默认 64 / 4 / 120
    cfg = load_config()
    assert cfg.embedding_batch_size == 64
    assert cfg.embedding_max_retries == 4
    assert cfg.embedding_timeout_seconds == 120

    # 批次大小非法或 ≤0 → 回退 64
    monkeypatch.setenv("EMBEDDING_BATCH_SIZE", "0")
    assert load_config().embedding_batch_size == 64
    monkeypatch.setenv("EMBEDDING_BATCH_SIZE", "abc")
    assert load_config().embedding_batch_size == 64
    monkeypatch.setenv("EMBEDDING_BATCH_SIZE", "128")
    assert load_config().embedding_batch_size == 128

    # EMBEDDING_MAX_RETRIES=0 是合法值，表示"不重试"
    monkeypatch.setenv("EMBEDDING_MAX_RETRIES", "0")
    assert load_config().embedding_max_retries == 0
    monkeypatch.setenv("EMBEDDING_MAX_RETRIES", "abc")
    assert load_config().embedding_max_retries == 4

    # 超时秒数非法或 ≤0 → 回退 120；合法值照常生效
    monkeypatch.setenv("EMBEDDING_TIMEOUT_SECONDS", "0")
    assert load_config().embedding_timeout_seconds == 120
    monkeypatch.setenv("EMBEDDING_TIMEOUT_SECONDS", "abc")
    assert load_config().embedding_timeout_seconds == 120
    monkeypatch.setenv("EMBEDDING_TIMEOUT_SECONDS", "300")
    assert load_config().embedding_timeout_seconds == 300


def test_timeout_configurable_via_config(monkeypatch):
    cfg = _make_config(embedding_timeout_seconds=30)
    rec = _patched_embedder(monkeypatch, _FakeResponse(200, _ok_response((0, [0.5]))))

    get_embeddings(["x"], cfg)

    assert rec.calls[0]["timeout"] == 30


# ── 11. 重试（429 / 5xx / 传输异常 / 退避 / Retry-After） ─────


def _patch_sleep(monkeypatch) -> List[float]:
    """把 embedder._sleep 换成记录器，返回记录列表（不真睡）。"""
    sleeps: List[float] = []
    monkeypatch.setattr(embedder_mod, "_sleep", lambda seconds: sleeps.append(seconds))
    return sleeps


def test_retry_once_on_429_then_success(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, [
        _FakeResponse(429, {"error": "rate limited"}),
        _FakeResponse(200, _ok_response((0, [0.1, 0.2]))),
    ])
    sleeps = _patch_sleep(monkeypatch)

    out = get_embeddings(["hello"], cfg)

    assert out == [[0.1, 0.2]]
    assert len(rec.calls) == 2
    assert sleeps == [2.0], "首次重试前应等待 2 秒"


def test_retry_after_header_beats_backoff(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, [
        _FakeResponse(429, {"error": "rate limited"},
                      headers={"Retry-After": "7"}),
        _FakeResponse(200, _ok_response((0, [0.1]))),
    ])
    sleeps = _patch_sleep(monkeypatch)

    get_embeddings(["x"], cfg)

    assert len(rec.calls) == 2
    assert sleeps == [7.0], "带正整数 Retry-After 时应等服务端要求的秒数"


def test_retry_backoff_doubles_each_attempt(monkeypatch):
    """连续 429 时退避序列应为 2、4、8、16。"""
    cfg = _make_config(embedding_max_retries=4)
    rec = _patched_embedder(monkeypatch, [
        _FakeResponse(429, {"error": "rate limited"}) for _ in range(5)
    ])
    sleeps = _patch_sleep(monkeypatch)

    with pytest.raises(RuntimeError, match="HTTP 429"):
        get_embeddings(["x"], cfg)

    assert len(rec.calls) == 5, "1 次原始请求 + 4 次重试"
    assert sleeps == [2.0, 4.0, 8.0, 16.0]


def test_retry_exhausted_raises_last_error(monkeypatch):
    cfg = _make_config(embedding_max_retries=2)
    rec = _patched_embedder(monkeypatch, [
        _FakeResponse(429, {"error": "rate limited"}) for _ in range(3)
    ])
    sleeps = _patch_sleep(monkeypatch)

    with pytest.raises(RuntimeError, match="HTTP 429"):
        get_embeddings(["x"], cfg)

    assert len(rec.calls) == 3, "1 次原始请求 + 2 次重试"
    assert sleeps == [2.0, 4.0]


def test_no_retry_on_client_error_400(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, _FakeResponse(400, {"error": "bad request"}))
    sleeps = _patch_sleep(monkeypatch)

    with pytest.raises(RuntimeError, match="HTTP 400"):
        get_embeddings(["x"], cfg)

    assert len(rec.calls) == 1, "400 这类 4xx 不应重试"
    assert sleeps == []


def test_retry_on_5xx_then_success(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, [
        _FakeResponse(503, {"error": "upstream failure"}),
        _FakeResponse(200, _ok_response((0, [0.9]))),
    ])
    sleeps = _patch_sleep(monkeypatch)

    out = get_embeddings(["x"], cfg)

    assert out == [[0.9]]
    assert len(rec.calls) == 2
    assert sleeps == [2.0]


def test_retry_on_transport_timeout_then_success(monkeypatch):
    cfg = _make_config()
    rec = _patched_embedder(monkeypatch, [
        httpx.ReadTimeout("read timed out"),
        _FakeResponse(200, _ok_response((0, [0.4]))),
    ])
    sleeps = _patch_sleep(monkeypatch)

    out = get_embeddings(["x"], cfg)

    assert out == [[0.4]]
    assert len(rec.calls) == 2
    assert sleeps == [2.0]


def test_transport_error_retries_exhausted_reraises(monkeypatch):
    cfg = _make_config(embedding_max_retries=1)
    rec = _patched_embedder(monkeypatch, [
        httpx.ConnectError("connection refused"),
        httpx.ConnectError("connection refused"),
    ])
    sleeps = _patch_sleep(monkeypatch)

    with pytest.raises(httpx.ConnectError):
        get_embeddings(["x"], cfg)

    assert len(rec.calls) == 2, "1 次原始请求 + 1 次重试"
    assert sleeps == [2.0]


# ── 12. 结果数量校验 ────────────────────────────────────────


def test_count_mismatch_raises_runtime_error(monkeypatch):
    cfg = _make_config()
    # 3 条 input 只回 2 条向量 → 拒绝返回，避免错位向量写进向量库
    rec = _patched_embedder(
        monkeypatch,
        _FakeResponse(200, _ok_response((0, [0.1]), (1, [0.2]))),
    )

    with pytest.raises(RuntimeError) as exc_info:
        get_embeddings(["a", "b", "c"], cfg)

    message = str(exc_info.value)
    assert "期望" in message and "实际" in message
    assert "3" in message and "2" in message
