"""
通过 Jina Reader API 将任意 URL（网页或 PDF）转换为 Markdown 文本。
API 文档：https://jina.ai/reader/
用法：GET https://r.jina.ai/{目标URL}，可选 Bearer token 提升限速额度。
"""
import httpx

from config import Config

JINA_READER_BASE = "https://r.jina.ai/"
# Jina Reader 固定在响应开头放几行头信息（Title: / URL Source: / Final URL: 等），
# 正文从「Markdown Content:」这一行之后开始。
JINA_CONTENT_MARKER = "Markdown Content:"


def extract_markdown_body(text: str) -> str:
    """取 Jina Reader 响应里「Markdown Content:」之后的正文（去掉首尾空白）。

    源页面渲染不出正文时（2026-12-17 泳道扩量实测：601857、601888、601899 三家公司的年报），
    Jina 仍返回 HTTP 200，但正文为空、只剩那段固定头（约 180 个字符）。
    调用方按「正文是否为空」决定跳过还是回退摘要，不能把这段固定头当成正文。
    固定头总在响应最前面，所以按第一次出现的位置切：正文里即使再次出现这几个字也不会被误判。
    """
    idx = text.find(JINA_CONTENT_MARKER)
    body = text[idx + len(JINA_CONTENT_MARKER):] if idx >= 0 else text
    return body.strip()


def crawl_url(url: str, cfg: Config, timeout: float = 60.0) -> str:
    """
    使用 Jina Reader API 抓取指定 URL，返回 Markdown 全文。
    支持网页（如 cninfo 公告页）和 PDF 直链。
    HTTP 200 但正文为空（只有固定头）时返回空字符串，让调用方按「没有正文」处理。
    """
    headers = {"Accept": "text/plain"}
    if cfg.jina_api_key:
        headers["Authorization"] = f"Bearer {cfg.jina_api_key}"

    resp = httpx.get(
        JINA_READER_BASE + url,
        headers=headers,
        timeout=timeout,
        follow_redirects=True,
    )
    resp.raise_for_status()
    if not extract_markdown_body(resp.text):
        return ""
    return resp.text
