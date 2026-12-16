"""ingest_client.ingest_vectors 成功判定的单元测试。

不依赖真实 frontend / Qdrant / 任何外部服务。
通过 monkeypatch 把 ingest_client.httpx.post 替换成 canned 响应，
把 ingest_client.get_admin_jwt 替换成固定假 token，
验证「HTTP 成功且 upserted == 切片数才算成功」的判定逻辑：

  1. 点数相等（HTTP 200）            → True
  2. 点数不等（HTTP 200 但少写）      → False，不抛异常
  3. HTTP 502 带 errorCode / error   → False，错误码原样打印
  4. HTTP 200 但响应不是 JSON         → False
  5. 请求本身抛异常                   → False
"""
import os
import sys
from typing import Any, Dict, List

import pytest

# 把 rag_ingestion 目录加入 path，允许 import 同包模块
_RAG_DIR = os.path.dirname(os.path.abspath(__file__))
if _RAG_DIR not in sys.path:
    sys.path.insert(0, _RAG_DIR)

import ingest_client
from ingest_client import ingest_vectors
from config import Config


# ── 假响应工具 ───────────────────────────────────────────────


class _FakeResponse:
    def __init__(self, status_code: int, body: Any = None, json_error: Exception = None):
        self.status_code = status_code
        self._body = body
        self._json_error = json_error
        if json_error is None and body is not None:
            self.text = str(body)
        else:
            self.text = "not-json-body"

    def json(self):
        if self._json_error is not None:
            raise self._json_error
        return self._body


class _RecorderPost:
    """模拟 httpx.post，记录每次调用的 (url, json, headers, timeout)。"""

    def __init__(self, response: _FakeResponse = None, exc: Exception = None):
        self.response = response
        self.exc = exc
        self.calls: List[Dict[str, Any]] = []

    def __call__(self, url, json=None, headers=None, timeout=None, **kwargs):
        self.calls.append({
            "url": url,
            "json": json,
            "headers": headers or {},
            "timeout": timeout,
        })
        if self.exc is not None:
            raise self.exc
        return self.response


# ── 工具: 最小 Config + patch ────────────────────────────────


def _make_config() -> Config:
    return Config(
        service_base_url="http://localhost:8090",
        jina_api_key="",
        embedding_base_url="https://example.invalid/v1",
        embedding_api_key="ek",
        embedding_model="m",
        embedding_dim=1024,
        login_username="admin",
        login_password="password",
    )


@pytest.fixture
def patched(monkeypatch):
    """返回 (安装桩, capsys 由 pytest 自带)；固定假 token，不触发真实登录。"""
    monkeypatch.setattr(ingest_client, "get_admin_jwt", lambda cfg, session=None: "jwt-fake")
    return monkeypatch


def _install(monkeypatch, recorder: _RecorderPost) -> None:
    monkeypatch.setattr(ingest_client.httpx, "post", recorder)


def _sample_chunks(n: int):
    return (
        [f"chunk-{i}" for i in range(n)],
        [[0.1, 0.2] for _ in range(n)],
    )


# ── 用例 ─────────────────────────────────────────────────────


def test_success_when_upserted_equals_chunks(patched, capsys):
    """HTTP 200 且 upserted == 切片数 → True。"""
    chunks, embeddings = _sample_chunks(2)
    recorder = _RecorderPost(_FakeResponse(200, {"upserted": 2, "docId": "ann_1"}))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_1", "announcement", chunks, embeddings, {})

    assert ok is True
    assert len(recorder.calls) == 1
    call = recorder.calls[0]
    assert call["url"] == "http://localhost:8090/rag/ingest"
    assert call["json"]["docId"] == "ann_1"
    assert call["json"]["docType"] == "announcement"
    assert len(call["json"]["chunks"]) == 2
    assert call["json"]["chunks"][0]["text"] == "chunk-0"
    assert call["headers"]["Authorization"] == "Bearer jwt-fake"


def test_success_with_zero_upserted_and_zero_chunks(patched):
    """0 切片 + upserted=0 也算相等（run.py 不会这样调用，但判定本身成立）。"""
    recorder = _RecorderPost(_FakeResponse(200, {"upserted": 0, "docId": "ann_1"}))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_1", "announcement", [], [], {})

    assert ok is True


def test_failure_when_upserted_mismatch_no_exception(patched, capsys):
    """HTTP 200 但 upserted 与切片数不等 → False，且不抛异常。"""
    chunks, embeddings = _sample_chunks(3)
    recorder = _RecorderPost(_FakeResponse(200, {"upserted": 1, "docId": "ann_2"}))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_2", "announcement", chunks, embeddings, {})

    assert ok is False
    out = capsys.readouterr().out
    assert "upserted=1" in out
    assert "期望切片数=3" in out


def test_failure_when_upserted_missing(patched):
    """HTTP 200 但响应缺 upserted 字段 → False。"""
    chunks, embeddings = _sample_chunks(1)
    recorder = _RecorderPost(_FakeResponse(200, {"docId": "ann_3"}))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_3", "announcement", chunks, embeddings, {})

    assert ok is False


def test_failure_on_http_502_with_error_code(patched, capsys):
    """HTTP 502 带 errorCode / error → False，服务端错误码原样打印。"""
    chunks, embeddings = _sample_chunks(2)
    recorder = _RecorderPost(_FakeResponse(502, {
        "error": "vector store unavailable",
        "errorCode": "VECTOR_STORE_UNAVAILABLE",
    }))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_4", "announcement", chunks, embeddings, {})

    assert ok is False
    out = capsys.readouterr().out
    assert "VECTOR_STORE_UNAVAILABLE" in out
    assert "vector store unavailable" in out
    assert "HTTP 502" in out


def test_failure_on_http_502_without_json_body(patched):
    """HTTP 502 且响应体不是 JSON → False，不抛异常。"""
    chunks, embeddings = _sample_chunks(2)
    recorder = _RecorderPost(_FakeResponse(502, json_error=ValueError("no json")))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_5", "announcement", chunks, embeddings, {})

    assert ok is False


def test_failure_when_response_not_json(patched, capsys):
    """HTTP 200 但响应不是 JSON → False。"""
    chunks, embeddings = _sample_chunks(2)
    recorder = _RecorderPost(_FakeResponse(200, json_error=ValueError("bad json")))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_6", "announcement", chunks, embeddings, {})

    assert ok is False
    out = capsys.readouterr().out
    assert "不是 JSON" in out


def test_failure_when_request_raises(patched, capsys):
    """httpx.post 本身抛异常（连接失败/超时）→ False。"""
    chunks, embeddings = _sample_chunks(1)
    recorder = _RecorderPost(exc=RuntimeError("connection refused"))
    _install(patched, recorder)

    ok = ingest_vectors(_make_config(), "ann_7", "announcement", chunks, embeddings, {})

    assert ok is False
    out = capsys.readouterr().out
    assert "connection refused" in out
