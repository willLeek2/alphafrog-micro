"""
调 OpenAI 兼容 embedding API（通过 OpenRouter 或其他 provider）。
"""
import time
from typing import Dict, List

import httpx

from config import Config


def _sleep(seconds: float) -> None:
    """重试之间的等待，收口成模块级函数方便单测 monkeypatch（真实实现就是 time.sleep）。"""
    time.sleep(seconds)


def _retry_wait_seconds(retry_no: int, resp) -> float:
    """
    计算第 retry_no（从 1 开始）次重试前的等待秒数：指数退避 2、4、8、16、...。
    如果响应带 Retry-After 头且是正整数，取 max(退避值, Retry-After)。
    """
    wait = float(2 ** retry_no)
    resp_headers = getattr(resp, "headers", None)
    raw_retry_after = resp_headers.get("Retry-After") if resp_headers else None
    if raw_retry_after:
        try:
            retry_after = int(str(raw_retry_after).strip())
        except ValueError:
            retry_after = 0
        if retry_after > 0:
            wait = max(wait, float(retry_after))
    return wait


def get_embeddings(
    texts: List[str], cfg: Config
) -> List[List[float]]:
    """
    批量获取 embedding 向量。
    使用 OpenAI 兼容格式：POST /embeddings。

    一篇文档的切片可能多达几百条（年报类公告实测 300~600 片），整包塞进单个
    请求会被上游供应商限流（HTTP 429，2026-12-17 测试环境真实故障），所以：

      - 按 cfg.embedding_batch_size 把 texts 切成多批，逐批请求，按原顺序拼接；
      - 对 HTTP 429 / 5xx / httpx 传输层异常（连接、读写超时）做有限次重试，
        指数退避（首次 2 秒，之后翻倍），Retry-After 头更大时听服务端的；
      - 其他 4xx（400/401/403/404 等）不重试，立刻抛出；
      - 返回前校验拼接结果条数与输入一致，防止错位的向量写进向量库。
    """
    if not texts:
        return []

    url = f"{cfg.embedding_base_url.rstrip('/')}/embeddings"
    headers = {
        "Authorization": f"Bearer {cfg.embedding_api_key}",
        "Content-Type": "application/json",
    }

    # OpenRouter provider order (仅对 OpenRouter endpoint 发送)
    is_openrouter = "openrouter.ai" in cfg.embedding_base_url

    result: List[List[float]] = []
    for batch_no, start in enumerate(
        range(0, len(texts), cfg.embedding_batch_size), start=1
    ):
        batch = texts[start:start + cfg.embedding_batch_size]
        result.extend(
            _embed_one_batch(url, headers, batch, cfg, is_openrouter, batch_no)
        )

    if len(result) != len(texts):
        raise RuntimeError(
            f"embedding 数量不符: 期望 {len(texts)} 条, 实际拼到 {len(result)} 条; "
            "分批拼接结果错位, 拒绝返回(避免错位向量写进向量库)"
        )
    return result


def _embed_one_batch(
    url: str,
    headers: Dict[str, str],
    batch_texts: List[str],
    cfg: Config,
    is_openrouter: bool,
    batch_no: int,
) -> List[List[float]]:
    """发送一批切片，带有限次重试；成功时返回这批的向量（批内按 index 排序）。"""
    payload: Dict = {
        "model": cfg.embedding_model,
        "input": batch_texts,
    }
    if cfg.embedding_dim:
        payload["dimensions"] = cfg.embedding_dim
    if is_openrouter and cfg.embedding_provider_order:
        payload["provider"] = {"order": cfg.embedding_provider_order}

    retry_no = 0  # 已经执行的重试次数
    while True:
        try:
            resp = httpx.post(
                url,
                json=payload,
                headers=headers,
                timeout=cfg.embedding_timeout_seconds,
            )
            status = resp.status_code
            if status == 429 or status >= 500:
                # 限流 / 服务端错误：可重试
                if retry_no >= cfg.embedding_max_retries:
                    # 重试用尽：按原行为抛最后一次响应的异常（raise_for_status 类型）
                    resp.raise_for_status()
                # 第 retry_no+1 次重试：退避 2^retry_no 秒（2、4、8、16、...）
                wait = _retry_wait_seconds(retry_no + 1, resp)
                retry_no += 1
                print(
                    f"  [embed] 第 {batch_no} 批 HTTP {status}，"
                    f"第 {retry_no} 次重试前等待 {wait:g} 秒"
                )
                _sleep(wait)
                continue
            # 其余状态码（包括 400/401/403/404 等不可重试的 4xx）在这里抛出
            resp.raise_for_status()
        except httpx.TransportError as exc:
            # 连接/读写超时等传输层异常：同样有限次重试，纯指数退避
            if retry_no >= cfg.embedding_max_retries:
                raise
            wait = float(2 ** (retry_no + 1))
            retry_no += 1
            print(
                f"  [embed] 第 {batch_no} 批 {type(exc).__name__}，"
                f"第 {retry_no} 次重试前等待 {wait:g} 秒"
            )
            _sleep(wait)
            continue
        data = resp.json()["data"]
        # 批内按响应里的 index 排序；批次之间按调用顺序拼接
        data.sort(key=lambda x: x["index"])
        return [item["embedding"] for item in data]
