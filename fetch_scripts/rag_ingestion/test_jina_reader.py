"""jina_reader 的单元测试（不连真实网络，monkey-patch httpx.get）。

背景：2026-12-17 泳道扩量实测，三家公司的年报页面 Jina 返回 HTTP 200 但正文为空，
只有固定头（Title:/URL Source:/Final URL:/Markdown Content:），脚本把这段头
当成正文切成 1 个切片向量化了。修复后 crawl_url 对这种响应返回空字符串，
调用方按「没有正文」跳过（公告）或回退摘要（研报）。
"""
import httpx
import pytest

import jina_reader
from jina_reader import JINA_CONTENT_MARKER, crawl_url, extract_markdown_body


class _FakeResponse:
    def __init__(self, status_code=200, text=""):
        self.status_code = status_code
        self.text = text

    def raise_for_status(self):
        if self.status_code >= 400:
            raise httpx.HTTPStatusError("HTTP %s" % self.status_code,
                                        request=None, response=None)


HEADER_ONLY = ("Title: 中国石油:中国石油2023年年度报告\n"
               "URL Source: https://static.cninfo.com.cn/finalpage/2024-03-28/xxxx.PDF\n"
               "Markdown Content:\n")


def _patch_get(monkeypatch, responses):
    calls = []

    def fake_get(url, headers=None, timeout=None, follow_redirects=False):
        calls.append({"url": url, "headers": headers, "timeout": timeout})
        item = responses.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    monkeypatch.setattr(jina_reader.httpx, "get", fake_get)
    return calls


class _Cfg:
    jina_api_key = ""


# ── extract_markdown_body ─────────────────────────────────────


def test_extract_body_after_marker():
    text = HEADER_ONLY + "\n# 第一节 重要提示\n\n正文内容。\n"
    assert extract_markdown_body(text) == "# 第一节 重要提示\n\n正文内容。"


def test_extract_body_header_only_is_empty():
    assert extract_markdown_body(HEADER_ONLY) == ""


def test_extract_body_marker_missing_returns_whole_text_stripped():
    assert extract_markdown_body("  没有固定头的正文  ") == "没有固定头的正文"


def test_extract_body_uses_first_marker():
    """固定头在最前面，按第一次出现切；正文里再次出现这几个字不会被误判成空正文。"""
    text = HEADER_ONLY + "正文里也提到了 Markdown Content: 这几个字\n"
    assert extract_markdown_body(text) == "正文里也提到了 Markdown Content: 这几个字"


def test_extract_body_body_ending_with_marker_is_not_empty():
    text = HEADER_ONLY + "正常正文。\nMarkdown Content:"
    assert extract_markdown_body(text) == "正常正文。\nMarkdown Content:"


def test_extract_body_whitespace_only_is_empty():
    assert extract_markdown_body(HEADER_ONLY + "  \n\t \n") == ""


# ── crawl_url ─────────────────────────────────────────────────


def test_crawl_url_header_only_returns_empty_string(monkeypatch):
    _patch_get(monkeypatch, [_FakeResponse(200, HEADER_ONLY)])

    assert crawl_url("https://example.com/a.pdf", _Cfg()) == ""


def test_crawl_url_with_body_returns_full_text_unchanged(monkeypatch):
    full = HEADER_ONLY + "\n正文内容，足够长。\n"
    _patch_get(monkeypatch, [_FakeResponse(200, full)])

    assert crawl_url("https://example.com/a.pdf", _Cfg()) == full


def test_crawl_url_without_marker_returns_text(monkeypatch):
    _patch_get(monkeypatch, [_FakeResponse(200, "纯正文，没有 Jina 固定头")])

    assert crawl_url("https://example.com/a.pdf", _Cfg()) == "纯正文，没有 Jina 固定头"


def test_crawl_url_sends_reader_prefix_and_accept_header(monkeypatch):
    calls = _patch_get(monkeypatch, [_FakeResponse(200, HEADER_ONLY + "正文")])

    cfg = _Cfg()
    cfg.jina_api_key = "k"
    crawl_url("https://example.com/a.pdf", cfg, timeout=5)

    assert calls[0]["url"] == jina_reader.JINA_READER_BASE + "https://example.com/a.pdf"
    assert calls[0]["headers"]["Accept"] == "text/plain"
    assert calls[0]["headers"]["Authorization"] == "Bearer k"
    assert calls[0]["timeout"] == 5


def test_crawl_url_http_error_raises(monkeypatch):
    _patch_get(monkeypatch, [_FakeResponse(502, "bad gateway")])

    with pytest.raises(httpx.HTTPStatusError):
        crawl_url("https://example.com/a.pdf", _Cfg())


def test_crawl_url_transport_error_raises(monkeypatch):
    _patch_get(monkeypatch, [httpx.ConnectError("boom")])

    with pytest.raises(httpx.ConnectError):
        crawl_url("https://example.com/a.pdf", _Cfg())
