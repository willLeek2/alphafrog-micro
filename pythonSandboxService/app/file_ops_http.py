"""受控单文件接口的 FastAPI 路由（/workspace-files/*）。

HTTP JSON 键名与 pythonSandbox.proto 新增消息经 SandboxProtoJsonCodec
转 snake_case 后一致；业务拒绝返回 HTTP 200 + 统一错误体
``{"code", "message", "retryable"}``，传输/系统故障仍走 5xx。

路由构造与全应用解耦：``build_file_ops_router(service)`` 返回一个
APIRouter，测试可以直接挂到裸 ``FastAPI()`` 上而不触发全应用 lifespan。
"""
from __future__ import annotations

import asyncio
from typing import Any, Callable, Optional, Type

from fastapi import APIRouter
from pydantic import BaseModel

from app.file_ops import FileOpError, FileOpsService
from app.models import (
    AbortSandboxFileWriteReply,
    AbortSandboxFileWriteRequest,
    BeginSandboxFileWriteReply,
    BeginSandboxFileWriteRequest,
    DeleteSandboxFileReply,
    DeleteSandboxFileRequest,
    FinishSandboxFileWriteReply,
    FinishSandboxFileWriteRequest,
    GetSkillCatalogDigestReply,
    GetSkillCatalogDigestRequest,
    ListSandboxFilesReply,
    ListSandboxFilesRequest,
    ReadSandboxFileChunkReply,
    ReadSandboxFileChunkRequest,
    ReplaceSandboxFileTextReply,
    ReplaceSandboxFileTextRequest,
    SearchSandboxFilesReply,
    SearchSandboxFilesRequest,
    WriteSandboxFileChunkReply,
    WriteSandboxFileChunkRequest,
)


def build_file_ops_router(service: FileOpsService) -> APIRouter:
    """构造 /workspace-files 路由，所有处理器在 worker 线程里调用服务对象。"""
    router = APIRouter(prefix="/workspace-files", tags=["workspace-files"])

    async def _call(
        handler: Callable[[Any], Any],
        request: Any,
        reply_cls: Type[BaseModel],
    ) -> BaseModel:
        try:
            return await asyncio.to_thread(handler, request)
        except FileOpError as error:
            return reply_cls(error=error.to_payload())

    @router.post(
        "/list",
        response_model=ListSandboxFilesReply,
        response_model_exclude_none=True,
    )
    async def list_files(request: ListSandboxFilesRequest) -> BaseModel:
        return await _call(service.list_files, request, ListSandboxFilesReply)

    @router.post(
        "/read",
        response_model=ReadSandboxFileChunkReply,
        response_model_exclude_none=True,
    )
    async def read_file_chunk(request: ReadSandboxFileChunkRequest) -> BaseModel:
        return await _call(service.read_file_chunk, request, ReadSandboxFileChunkReply)

    @router.post(
        "/write/begin",
        response_model=BeginSandboxFileWriteReply,
        response_model_exclude_none=True,
    )
    async def begin_write(request: BeginSandboxFileWriteRequest) -> BaseModel:
        return await _call(service.begin_write, request, BeginSandboxFileWriteReply)

    @router.post(
        "/write/chunk",
        response_model=WriteSandboxFileChunkReply,
        response_model_exclude_none=True,
    )
    async def write_chunk(request: WriteSandboxFileChunkRequest) -> BaseModel:
        return await _call(service.write_chunk, request, WriteSandboxFileChunkReply)

    @router.post(
        "/write/finish",
        response_model=FinishSandboxFileWriteReply,
        response_model_exclude_none=True,
    )
    async def finish_write(request: FinishSandboxFileWriteRequest) -> BaseModel:
        return await _call(service.finish_write, request, FinishSandboxFileWriteReply)

    @router.post(
        "/write/abort",
        response_model=AbortSandboxFileWriteReply,
        response_model_exclude_none=True,
    )
    async def abort_write(request: AbortSandboxFileWriteRequest) -> BaseModel:
        return await _call(service.abort_write, request, AbortSandboxFileWriteReply)

    @router.post(
        "/replace",
        response_model=ReplaceSandboxFileTextReply,
        response_model_exclude_none=True,
    )
    async def replace_text(request: ReplaceSandboxFileTextRequest) -> BaseModel:
        return await _call(service.replace_text, request, ReplaceSandboxFileTextReply)

    @router.post(
        "/delete",
        response_model=DeleteSandboxFileReply,
        response_model_exclude_none=True,
    )
    async def delete_file(request: DeleteSandboxFileRequest) -> BaseModel:
        return await _call(service.delete_file, request, DeleteSandboxFileReply)

    @router.post(
        "/search",
        response_model=SearchSandboxFilesReply,
        response_model_exclude_none=True,
    )
    async def search_files(request: SearchSandboxFilesRequest) -> BaseModel:
        return await _call(service.search_files, request, SearchSandboxFilesReply)

    @router.post(
        "/skill-catalog-digest",
        response_model=GetSkillCatalogDigestReply,
        response_model_exclude_none=True,
    )
    async def skill_catalog_digest(
        request: Optional[GetSkillCatalogDigestRequest] = None,
    ) -> BaseModel:
        payload = request if request is not None else GetSkillCatalogDigestRequest()
        return await _call(
            service.get_skill_catalog_digest, payload, GetSkillCatalogDigestReply
        )

    return router
