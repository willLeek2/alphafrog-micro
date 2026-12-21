"""
调 alphafrog frontend 的 /rag/ingest 端点，由 frontend 转发到 externalInfoService 写入 Qdrant。
"""
from typing import List

import httpx

from config import Config
from auth_client import get_admin_jwt


def ingest_vectors(
    cfg: Config,
    doc_id: str,
    doc_type: str,           # "announcement" | "research_report"
    chunks: List[str],
    embeddings: List[List[float]],
    metadata: dict,
) -> bool:
    """
    将 chunk + embedding 通过 frontend 转发到 Qdrant ingestion 端点。
    返回是否成功。

    成功判定：HTTP 成功，并且响应 JSON 里的 upserted（服务端实际写入点数）
    等于本次切片数。任一不满足都按失败处理，避免"静默写入 0 条也标记完成"。
    """
    url = cfg.service_base_url.rstrip("/") + "/rag/ingest"
    headers = {
        "Authorization": f"Bearer {get_admin_jwt(cfg)}",
        "Content-Type": "application/json",
    }
    payload = {
        "docId": doc_id,
        "docType": doc_type,
        "chunks": [
            {
                "text": chunk,
                "embedding": embedding,
                "metadata": metadata,
            }
            for chunk, embedding in zip(chunks, embeddings)
        ],
    }

    try:
        resp = httpx.post(url, json=payload, headers=headers, timeout=120.0)
    except Exception as e:
        print(f"[ingest_client] doc_id={doc_id}: 请求异常: {e}")
        return False

    if resp.status_code >= 400:
        # 失败时服务端返回 {"error": "...", "errorCode": "..."}，原样打印便于排查
        try:
            body = resp.json()
            error_code = body.get("errorCode", "")
            error_text = body.get("error", "")
        except Exception:
            error_code, error_text = "", ""
        if error_code or error_text:
            print(
                f"[ingest_client] doc_id={doc_id}: 写入失败 "
                f"HTTP {resp.status_code} errorCode={error_code} error={error_text}"
            )
        else:
            print(f"[ingest_client] doc_id={doc_id}: 写入失败 HTTP {resp.status_code}")
        return False

    try:
        body = resp.json()
    except Exception:
        print(
            f"[ingest_client] doc_id={doc_id}: HTTP {resp.status_code} "
            f"但响应不是 JSON，无法核对写入点数"
        )
        return False

    upserted = body.get("upserted")
    if upserted != len(chunks):
        print(
            f"[ingest_client] doc_id={doc_id}: 写入点数不符 "
            f"upserted={upserted!r} 期望切片数={len(chunks)}"
        )
        return False
    return True
