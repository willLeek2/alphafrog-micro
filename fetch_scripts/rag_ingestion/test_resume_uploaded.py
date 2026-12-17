"""run.py --resume-uploaded 补偿扫描路径的单元测试。

不依赖真实 DB / frontend / Jina / OSS / Embedding / Qdrant，全程 monkeypatch：

- DbClient 的取记录 / 读原文 / 标记方法换成内存桩，记录调用参数；
- run 模块里的 get_embeddings / ingest_vectors 换成桩；
- run 模块里的 crawl_url / upload_doc 换成"一旦调用就失败"的桩，
  证明补偿扫描不会重新抓网页、不会重新上传。

覆盖：
  1. 公告正常路径：stage=uploaded 取记录 → 读原文 → 切块 → ingest → 标记
  2. truncated 时按 nextOffset 翻页拼接
  3. nextOffset 不是整数或没有前进时抛错，不把半篇正文当成全文（不死循环）
     补偿扫描遇到这种翻页异常时该条不切块、不标记
  4. 记录缺少 oss_url 时跳过
  5. 读回正文为空时跳过；读回的对象只有网页转换服务的固定头、没有正文时同样跳过
     （旧逻辑上传过的空正文对象，补偿扫描不能把它标成已向量化）；
     摘要文本没有固定头，照常切块标记
  6. ingest 失败不标记
  7. 研报路径的 docId / metadata / 标记（含研报 metadata 新增的 ind_name 行业名称；
     记录缺 ind_name 或为 None 时补成空字符串；公告路径不带 ind_name）
  8. 原 process_announcements 全流程在上游重构后行为不变
"""
import os
import sys
from types import SimpleNamespace

import pytest

# 把 rag_ingestion 目录加入 path，允许 import 同包模块
_RAG_DIR = os.path.dirname(os.path.abspath(__file__))
if _RAG_DIR not in sys.path:
    sys.path.insert(0, _RAG_DIR)

import run
from run import (
    _chunk_embed_ingest,
    process_announcements,
    process_reports,
    read_document_full,
    resume_announcements,
    resume_reports,
)


# ── 桩 ───────────────────────────────────────────────────────


class _FakeDb:
    """内存版 DbClient 桩，记录取记录 / 读原文 / 写状态调用。"""

    def __init__(self, records=None, pages=None):
        self.records = records or []
        self.pages = pages or {}      # oss_url -> [按顺序的响应 dict]
        self._page_idx = {}
        self.list_calls = []
        self.read_calls = []
        self.marked = []              # (方法名, record_id)
        self.oss_updated = []         # (方法名, record_id, oss_url)

    def get_unprocessed_announcements(self, **kwargs):
        self.list_calls.append(("ann", kwargs))
        return self.records

    def get_unprocessed_reports(self, **kwargs):
        self.list_calls.append(("research", kwargs))
        return self.records

    def read_document(self, oss_key, offset=0, limit=None):
        self.read_calls.append({"ossKey": oss_key, "offset": offset, "limit": limit})
        seq = self.pages[oss_key]
        idx = self._page_idx.get(oss_key, 0)
        if idx >= len(seq):
            raise AssertionError(f"翻页次数超出预期: {oss_key} offset={offset}")
        self._page_idx[oss_key] = idx + 1
        return seq[idx]

    def update_announcement_oss_url(self, record_id, oss_url):
        self.oss_updated.append(("update_announcement_oss_url", record_id, oss_url))

    def update_report_oss_url(self, record_id, oss_url):
        self.oss_updated.append(("update_report_oss_url", record_id, oss_url))

    def mark_announcement_vectorized(self, record_id):
        self.marked.append(("mark_announcement_vectorized", record_id))

    def mark_report_vectorized(self, record_id):
        self.marked.append(("mark_report_vectorized", record_id))


class _IngestRecorder:
    """替换 run.ingest_vectors，记录调用并返回固定结果。"""

    def __init__(self, result=True):
        self.result = result
        self.calls = []

    def __call__(self, cfg, doc_id, doc_type, chunks, embeddings, metadata):
        self.calls.append({
            "doc_id": doc_id,
            "doc_type": doc_type,
            "chunks": list(chunks),
            "embeddings": embeddings,
            "metadata": dict(metadata),
        })
        return self.result


def _forbid(name):
    """补偿扫描绝不应该重新抓网页 / 重新上传。"""
    def _fail(*args, **kwargs):
        raise AssertionError(f"{name} 不应被调用")
    return _fail


@pytest.fixture
def patched_run(monkeypatch):
    """统一替换 run 模块里的外部依赖；返回 ingest 记录器（按用例改 result）。"""
    recorder = _IngestRecorder(result=True)
    monkeypatch.setattr(run, "ingest_vectors", recorder)
    monkeypatch.setattr(run, "get_embeddings", lambda texts, cfg: [[0.1, 0.2] for _ in texts])
    monkeypatch.setattr(run, "crawl_url", _forbid("crawl_url"))
    monkeypatch.setattr(run, "upload_doc", _forbid("upload_doc"))
    return recorder


_CFG = SimpleNamespace()


# ── read_document_full 翻页 ──────────────────────────────────


def test_read_document_full_single_page():
    db = _FakeDb(pages={"k": [{"content": "正文", "offset": 0, "nextOffset": -1,
                               "totalLength": 2, "truncated": False}]})
    assert read_document_full(db, "k") == "正文"
    assert db.read_calls == [{"ossKey": "k", "offset": 0, "limit": None}]


def test_read_document_full_paginates_by_next_offset():
    db = _FakeDb(pages={"k": [
        {"content": "AAAA", "offset": 0, "nextOffset": 4, "totalLength": 8, "truncated": True},
        {"content": "BBBB", "offset": 4, "nextOffset": -1, "totalLength": 8, "truncated": False},
    ]})
    assert read_document_full(db, "k") == "AAAABBBB"
    assert [c["offset"] for c in db.read_calls] == [0, 4]


def test_read_document_full_raises_when_next_offset_not_advancing():
    """服务端异常返回 nextOffset 不前进 → 抛错，不把半篇当全文，也不死循环。"""
    db = _FakeDb(pages={"k": [
        {"content": "AAAA", "offset": 0, "nextOffset": 0, "totalLength": 8, "truncated": True},
    ]})
    with pytest.raises(RuntimeError, match="没有前进"):
        read_document_full(db, "k")
    assert len(db.read_calls) == 1


def test_read_document_full_raises_when_next_offset_not_integer():
    """服务端返回的 nextOffset 不是整数（缺失、字符串）→ 抛错。"""
    db = _FakeDb(pages={"k": [
        {"content": "AAAA", "offset": 0, "nextOffset": "4", "totalLength": 8, "truncated": True},
    ]})
    with pytest.raises(RuntimeError, match="没有前进"):
        read_document_full(db, "k")
    assert len(db.read_calls) == 1


# ── 补偿扫描：公告 ───────────────────────────────────────────


def test_resume_announcements_happy_path(patched_run):
    oss = "alphafrog-rag/ann/000001.SZ/20260315_标题.md"
    db = _FakeDb(
        records=[{"id": 9, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "公告标题", "url": "http://example.invalid/page", "oss_url": oss}],
        pages={oss: [{"content": "已上传的公告正文", "offset": 0, "nextOffset": -1,
                      "totalLength": 8, "truncated": False}]},
    )

    resume_announcements(db, _CFG, limit=10, offset=0)

    # 取记录带 stage=uploaded，且 limit/offset 透传
    assert db.list_calls == [("ann", {"limit": 10, "offset": 0, "stage": "uploaded"})]
    assert len(patched_run.calls) == 1
    call = patched_run.calls[0]
    assert call["doc_id"] == "ann_9"
    assert call["doc_type"] == "announcement"
    assert call["chunks"] == ["已上传的公告正文"]
    assert call["metadata"] == {
        "doc_type": "announcement",
        "ts_code": "000001.SZ",
        "ann_date": 1797350400000,
        "title": "公告标题",
        "oss_url": oss,
    }
    # 成功才标记
    assert db.marked == [("mark_announcement_vectorized", 9)]
    # 公告 metadata 不带研报专有的 ind_name
    assert "ind_name" not in call["metadata"]
    # 不重新抓网页、不重新上传
    assert db.oss_updated == []


def test_resume_announcements_skips_record_without_oss_url(patched_run):
    db = _FakeDb(records=[{"id": 10, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                           "title": "无对象路径", "url": "u"}])

    resume_announcements(db, _CFG)

    assert patched_run.calls == []
    assert db.marked == []
    assert db.read_calls == []


def test_resume_announcements_skips_empty_content(patched_run):
    oss = "alphafrog-rag/ann/empty.md"
    db = _FakeDb(
        records=[{"id": 11, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "空正文", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": "", "offset": 0, "nextOffset": -1,
                      "totalLength": 0, "truncated": False}]},
    )

    resume_announcements(db, _CFG)

    assert patched_run.calls == []
    assert db.marked == []


def test_resume_announcements_skips_header_only_content(patched_run):
    """旧逻辑上传的对象只有 Jina 固定头、没有正文：读回后按「没有正文」跳过，不切块、不标记。"""
    oss = "alphafrog-rag/ann/header-only.md"
    header_only = ("Title: 中国石油:中国石油2023年年度报告\n"
                   "URL Source: https://static.cninfo.com.cn/finalpage/2024-03-28/xxxx.PDF\n"
                   "Markdown Content:\n")
    db = _FakeDb(
        records=[{"id": 14, "ts_code": "601857.SH", "ann_date": 1797350400000,
                  "title": "只有固定头", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": header_only, "offset": 0, "nextOffset": -1,
                      "totalLength": len(header_only), "truncated": False}]},
    )

    resume_announcements(db, _CFG)

    assert patched_run.calls == []
    assert db.marked == []


def test_resume_announcements_ingest_failure_does_not_mark(patched_run):
    patched_run.result = False
    oss = "alphafrog-rag/ann/fail.md"
    db = _FakeDb(
        records=[{"id": 12, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "写入失败", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": "正文内容", "offset": 0, "nextOffset": -1,
                      "totalLength": 4, "truncated": False}]},
    )

    resume_announcements(db, _CFG)

    assert len(patched_run.calls) == 1
    assert db.marked == []


def test_resume_announcements_paging_error_does_not_chunk_or_mark(patched_run):
    """翻页异常时该条按失败处理：不切块、不写入、不标记，留待下一轮补偿扫描。"""
    oss = "alphafrog-rag/ann/stuck.md"
    db = _FakeDb(
        records=[{"id": 15, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "翻页卡住", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": "AAAA", "offset": 0, "nextOffset": 0,
                      "totalLength": 8, "truncated": True}]},
    )

    resume_announcements(db, _CFG)

    assert patched_run.calls == []
    assert db.marked == []
    assert len(db.read_calls) == 1


def test_resume_announcements_paginated_text_is_chunked(patched_run):
    """truncated 的长文翻页拼接后整体切块。"""
    oss = "alphafrog-rag/ann/long.md"
    db = _FakeDb(
        records=[{"id": 13, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "长文", "url": "u", "oss_url": oss}],
        pages={oss: [
            {"content": "AAAA", "offset": 0, "nextOffset": 4, "totalLength": 8, "truncated": True},
            {"content": "BBBB", "offset": 4, "nextOffset": -1, "totalLength": 8, "truncated": False},
        ]},
    )

    resume_announcements(db, _CFG)

    assert patched_run.calls[0]["chunks"] == ["AAAABBBB"]
    assert [c["offset"] for c in db.read_calls] == [0, 4]


# ── 补偿扫描：研报 ───────────────────────────────────────────


def test_resume_reports_happy_path(patched_run):
    oss = "alphafrog-rag/research/600519.SH/20260310_研报.txt"
    db = _FakeDb(
        records=[{"id": 5, "ts_code": "600519.SH", "trade_date": 1797264000000,
                  "title": "研报标题", "abstr": "摘要", "url": "http://example.invalid/a.pdf",
                  "ind_name": "食品饮料", "oss_url": oss}],
        pages={oss: [{"content": "已上传的研报正文", "offset": 0, "nextOffset": -1,
                      "totalLength": 8, "truncated": False}]},
    )

    resume_reports(db, _CFG, limit=20, offset=0)

    assert db.list_calls == [("research", {"limit": 20, "offset": 0, "stage": "uploaded"})]
    call = patched_run.calls[0]
    assert call["doc_id"] == "report_5"
    assert call["doc_type"] == "research_report"
    assert call["chunks"] == ["已上传的研报正文"]
    assert call["metadata"] == {
        "doc_type": "research_report",
        "ts_code": "600519.SH",
        "trade_date": 1797264000000,
        "title": "研报标题",
        "oss_url": oss,
        "ind_name": "食品饮料",
    }
    assert db.marked == [("mark_report_vectorized", 5)]


def test_resume_reports_empty_ts_code_falls_back_to_empty_string(patched_run):
    oss = "alphafrog-rag/research/nocode.txt"
    db = _FakeDb(
        records=[{"id": 6, "trade_date": 1797264000000, "title": "无代码研报",
                  "abstr": "摘要", "url": "", "oss_url": oss}],
        pages={oss: [{"content": "摘要文本", "offset": 0, "nextOffset": -1,
                      "totalLength": 4, "truncated": False}]},
    )

    resume_reports(db, _CFG)

    assert patched_run.calls[0]["metadata"]["ts_code"] == ""
    # 记录里没有 ind_name 字段时，metadata 里补成空字符串，不报错
    assert patched_run.calls[0]["metadata"]["ind_name"] == ""
    assert db.marked == [("mark_report_vectorized", 6)]


def test_resume_reports_skips_header_only_content(patched_run):
    """研报补偿扫描遇到只有固定头的对象同样跳过（摘要非空也无法回退：对象已上传，这里不重抓）。"""
    oss = "alphafrog-rag/research/600519.SH/20260310_header-only.md"
    header_only = ("Title: 某研报\nURL Source: https://example.invalid/a.pdf\nMarkdown Content:\n")
    db = _FakeDb(
        records=[{"id": 7, "ts_code": "600519.SH", "trade_date": 1797264000000,
                  "title": "只有固定头", "abstr": "摘要", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": header_only, "offset": 0, "nextOffset": -1,
                      "totalLength": len(header_only), "truncated": False}]},
    )

    resume_reports(db, _CFG)

    assert patched_run.calls == []
    assert db.marked == []


def test_resume_reports_abstract_text_without_marker_is_resumed(patched_run):
    """「摘要当正文」上传的对象没有固定头：整段就是正文，照常切块、标记。"""
    oss = "alphafrog-rag/research/600519.SH/20260310_摘要.txt"
    db = _FakeDb(
        records=[{"id": 8, "ts_code": "600519.SH", "trade_date": 1797264000000,
                  "title": "摘要回退上传", "abstr": "摘要", "url": "u", "oss_url": oss}],
        pages={oss: [{"content": "这是摘要文本，没有固定头。", "offset": 0, "nextOffset": -1,
                      "totalLength": 14, "truncated": False}]},
    )

    resume_reports(db, _CFG)

    assert patched_run.calls[0]["doc_id"] == "report_8"
    assert patched_run.calls[0]["chunks"] == ["这是摘要文本，没有固定头。"]
    assert db.marked == [("mark_report_vectorized", 8)]


# ── 共用「切块到标记」逻辑：原全量路径行为不变 ────────────────


def test_process_announcements_still_crawls_uploads_and_marks(monkeypatch, patched_run):
    """重构后 process_announcements 仍走：抓网页 → 上传 → 写 oss_url → 切块 → ingest → 标记。"""
    crawl_calls = []
    upload_calls = []

    def fake_crawl(url, cfg, timeout=60):
        crawl_calls.append(url)
        return "# 公告\n全文内容"

    def fake_upload(cfg, doc_type, ts_code, date, title, content, file_extension=".md"):
        upload_calls.append((doc_type, ts_code, date, title, content))
        return "alphafrog-rag/ann/000001.SZ/20260315_公告.md"

    monkeypatch.setattr(run, "crawl_url", fake_crawl)
    monkeypatch.setattr(run, "upload_doc", fake_upload)
    db = _FakeDb(
        records=[{"id": 21, "ts_code": "000001.SZ", "ann_date": 1797350400000,
                  "title": "公告标题", "url": "http://example.invalid/page"}],
    )

    process_announcements(db, _CFG, limit=1)

    assert crawl_calls == ["http://example.invalid/page"]
    assert upload_calls == [("ann", "000001.SZ", 1797350400000, "公告标题", "# 公告\n全文内容")]
    assert db.oss_updated == [("update_announcement_oss_url", 21,
                               "alphafrog-rag/ann/000001.SZ/20260315_公告.md")]
    call = patched_run.calls[0]
    assert call["doc_id"] == "ann_21"
    assert call["metadata"]["oss_url"] == "alphafrog-rag/ann/000001.SZ/20260315_公告.md"
    # 公告 metadata 不带研报专有的 ind_name
    assert "ind_name" not in call["metadata"]
    assert db.marked == [("mark_announcement_vectorized", 21)]


def test_chunk_embed_ingest_empty_text_no_ingest(patched_run):
    """空文本切不出块 → 不调用 ingest、不标记。"""
    db = _FakeDb()

    _chunk_embed_ingest(
        db, _CFG, doc_kind="ann", record_id=1,
        ts_code_val="000001.SZ", date_val=1797350400000, title="t",
        markdown_text="   ", oss_url="k",
    )

    assert patched_run.calls == []
    assert db.marked == []


# ── 研报全量路径：ind_name 写进 metadata ─────────────────────


def _patch_reports_crawl_and_upload(monkeypatch):
    """研报全量路径要抓网页、上传 OSS；换成记录调用的桩（公告用例同款做法）。"""
    def fake_crawl(url, cfg, timeout=60):
        return "# 研报\n全文内容"

    def fake_upload(cfg, doc_type, ts_code, date, title, content, file_extension=".md"):
        return "alphafrog-rag/research/600519.SH/20260310_研报.md"

    monkeypatch.setattr(run, "crawl_url", fake_crawl)
    monkeypatch.setattr(run, "upload_doc", fake_upload)


def test_process_reports_passes_ind_name_into_metadata(monkeypatch, patched_run):
    """研报记录里有 ind_name 时，写进 chunk metadata 且值不变。"""
    _patch_reports_crawl_and_upload(monkeypatch)
    db = _FakeDb(
        records=[{"id": 31, "ts_code": "600519.SH", "trade_date": 1797264000000,
                  "title": "研报标题", "abstr": "摘要",
                  "url": "http://example.invalid/a.pdf", "ind_name": "食品饮料"}],
    )

    process_reports(db, _CFG, limit=1)

    assert len(patched_run.calls) == 1
    call = patched_run.calls[0]
    assert call["doc_id"] == "report_31"
    assert call["doc_type"] == "research_report"
    assert call["metadata"]["ind_name"] == "食品饮料"
    assert db.marked == [("mark_report_vectorized", 31)]


def test_process_reports_missing_or_none_ind_name_becomes_empty_string(monkeypatch, patched_run):
    """记录里没有 ind_name、或值为 None 时，metadata 里 ind_name 补成空字符串。"""
    _patch_reports_crawl_and_upload(monkeypatch)
    db = _FakeDb(
        records=[
            {"id": 32, "ts_code": "600519.SH", "trade_date": 1797264000000,
             "title": "缺 ind_name", "abstr": "摘要", "url": "http://example.invalid/a.pdf"},
            {"id": 33, "ts_code": "000858.SZ", "trade_date": 1797264000000,
             "title": "ind_name 为 None", "abstr": "摘要", "url": "http://example.invalid/b.pdf",
             "ind_name": None},
        ],
    )

    process_reports(db, _CFG, limit=2)

    assert [c["doc_id"] for c in patched_run.calls] == ["report_32", "report_33"]
    assert patched_run.calls[0]["metadata"]["ind_name"] == ""
    assert patched_run.calls[1]["metadata"]["ind_name"] == ""
    assert db.marked == [("mark_report_vectorized", 32), ("mark_report_vectorized", 33)]
