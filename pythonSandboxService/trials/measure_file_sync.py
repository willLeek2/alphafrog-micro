"""文件同步测量：方案（采样计划）与真实采集。

上传/下载两个方向都要测；1 兆字节档走沙箱原生文件接口（native_api），
50 兆字节档额外加测对象存储临时签名链接（presigned_url）流式传输通道。
每轮记录两条原始记录（上传一条、下载一条：起止时间、字节数、只读/只写、
成败、通道、sha256），往返一致率由报告按（通道, round_index）把同轮上传/
下载配对后比对 sha256 得出。

判定规则（见 trials/report.py 的 LARGE_FILE_SIZE_MIB 注释）：1 兆字节档两条
通道都可行，报告合并判定；50 兆字节档原生接口预计因单次传输体积上限（暂按
32 兆字节估计，真实上限待试验实测）全部失败，所以报告只按可行通道 presigned_url 判定，
原生接口样本如实落盘、进报告的附加汇总。

**今日真实采集只走 native_api 通道**：对象存储桶还没有就绪，签名链接通道
（presigned_url）一条样本都不产——报告对 50 兆字节档判"没有可行通道的样本，
无法判定"，对 1 兆字节档按合并后的 native_api 样本正常判定。这是如实的试验
结果，不是遗漏；桶就绪后把 run() 里的跳过条件放开即可补测。

测试数据的生命周期：每个体积档用 os.urandom 生成一次随机内容，写进系统
临时目录（tempfile.mkdtemp()，绝不写进代码仓库或结果根目录）里的源文件，
各轮下载各写一个目标文件；整轮采集结束后整目录删除。每轮一个新沙箱，远端
文件名带轮次（/tmp/p04-sync-<体积>mib-r<轮次>.bin），互不覆盖。

沙箱模板：文件同步只关心"传输耗时与内容一致"，沙箱本身只是传输的载体，
与冷启动的镜像体积语义无关，命令行也不给 file_sync 提供 --image 选项；所以
创建时 image_ref 传 None，由提供方从环境变量 AF_TRIAL_SANDBOX_TEMPLATE 取
（测试机填当前可用的预热模板）。这里刻意不传 None 以外的占位值——开发包对
空模板会退回默认名 base，阿里云一侧没有这个名字，提供方会在发请求之前拦下
并说清楚缺什么。

样本逐条回调：run() 每产出一条样本就调用一次 on_sample（命令行用它逐条追加
写盘）——上传记录在上传完成那一刻就回调、不等下载结束（下载最慢可能等
300 秒），运行中途被打断时已产出的样本不会丢。
"""

from __future__ import annotations

import hashlib
import os
import shutil
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path

from trials.errors import TrialError
from trials.raw_record import (
    FileSyncExtra,
    RawSample,
    RunHeader,
    make_sample,
    safe_error,
    utc_now_iso,
)
from trials.trial_params import TrialParams
from trials.providers.base import (
    CreateSandboxInput,
    SandboxIdInput,
    SandboxProvider,
    TransferInput,
)

SCENARIO = "file_sync"

# 命令行允许的两个样本体积（MiB），与验收线一一对应。
ALLOWED_SIZES_MIB: tuple[int, ...] = (1, 50)

DIRECTIONS: tuple[str, ...] = ("upload", "download")


@dataclass
class SamplePlan:
    """文件同步采样计划：每个分组是一个方向 × 通道 × 体积的组合，跑若干轮。"""

    description: str
    groups: list[dict] = field(default_factory=list)
    total_samples: int = 0


def plan(
    params: TrialParams,
    *,
    image_ref: str | None = None,
    data_size_mib: int | None = None,
    concurrency: int | None = None,
) -> SamplePlan:
    """生成文件同步采样计划。

    - 1 兆字节档：2 个方向 × file_sync_rounds 轮，只走 native_api；
    - 50 兆字节档：2 个方向 × file_sync_rounds 轮，native_api 与 presigned_url
      两种通道都测（验收线明确要求覆盖临时签名链接流式传输）。
    """
    if data_size_mib not in ALLOWED_SIZES_MIB:
        raise TrialError(
            f"文件同步试验的 --data-size-mib 只允许 {'/'.join(str(s) for s in ALLOWED_SIZES_MIB)}，"
            f"收到的是：{data_size_mib}"
        )
    size_mib = int(data_size_mib)
    groups: list[dict] = []
    if size_mib == 1:
        modes: tuple[str, ...] = ("native_api",)
    else:
        modes = ("native_api", "presigned_url")
    for mode in modes:
        for direction in DIRECTIONS:
            groups.append(
                {
                    "direction": direction,
                    "size_mib": size_mib,
                    "size_bytes": size_mib * 1024 * 1024,
                    "transfer_mode": mode,
                    # 下载是只读（从沙箱往外拉），上传是只写（往沙箱里写），
                    # 对齐"只读临时签名链接拉取、只写临时签名链接回传"的约束。
                    "access_mode": "read_only" if direction == "download" else "write_only",
                    "rounds": params.file_sync_rounds,
                    "sample_count": params.file_sync_rounds,
                }
            )
    total = sum(group["sample_count"] for group in groups)
    description = (
        f"文件同步：{size_mib} 兆字节，{len(DIRECTIONS)} 个方向"
        f"（upload 写入 / download 读出）× {params.file_sync_rounds} 轮"
        + (f"，{len(modes)} 种传输通道（{'/'.join(modes)}）" if len(modes) > 1 else "，原生接口通道")
        + f"，共 {total} 个样本；每条记录含起止时间、实际字节数、只读/只写、成败与 sha256"
        + (
            "；今日实际只采集 native_api 通道，presigned_url 因对象存储桶未就绪不采集"
            if size_mib == 50
            else ""
        )
    )
    return SamplePlan(description=description, groups=groups, total_samples=total)


def _destroy_quietly(provider: SandboxProvider, sandbox_id: str | None) -> None:
    """一轮结束销毁沙箱；销毁失败不再抛出（避免掩盖已经记录的样本结果）。

    试验参数 max_instance_ttl_seconds 到期自动销毁是最后一道保护：即使这里
    删除失败，实例也会在到期后被服务端杀掉，不会无限期泄漏计费。
    """
    if not sandbox_id:
        return
    try:
        provider.destroy(SandboxIdInput(sandbox_id=sandbox_id))
    except Exception:  # noqa: BLE001
        pass


def _elapsed_ms(started: float) -> int:
    """从 started（time.monotonic）起经过的毫秒数，至少记 1 毫秒。

    极快的失败按整毫秒截断会得到 0，报告会把 0 毫秒当成"缺少有效耗时"；
    实际发生的操作不可能没有耗时，统一至少记 1。
    """
    return max(1, int((time.monotonic() - started) * 1000))


def _extra(direction: str, size_mib: int, size_bytes, mode: str, round_index: int,
           started_at, finished_at, sha256) -> FileSyncExtra:
    """组装一条传输的场景专属字段（access_mode 与方向一一对应）。"""
    return FileSyncExtra(
        direction=direction,
        size_mib=size_mib,
        size_bytes=size_bytes,
        transfer_mode=mode,
        access_mode="read_only" if direction == "download" else "write_only",
        started_at=started_at,
        finished_at=finished_at,
        sha256=sha256,
        round_index=round_index,
    )


def _transfer_sample(
    header: RunHeader,
    provider: SandboxProvider,
    index: int,
    direction: str,
    size_mib: int,
    size_bytes: int,
    mode: str,
    round_index: int,
    sandbox_id: str,
    local_path: Path,
    remote_path: str,
    expected_sha: str,
) -> RawSample:
    """传输一次（上传或下载）并落一条样本；传输失败也落样本、不抛出。

    下载方向额外做内容核对：字节数与 sha256 都与上传时一致才算成功；不一致
    记 error_type=size_mismatch（这是要采集的真实结果，不是流程事故）。
    消息只带 sha256 前缀与字节数——测试数据本身不敏感，但消息保持简短。
    """
    started_at = utc_now_iso()
    started = time.monotonic()
    sha256: str | None = None
    transferred: int | None = None
    duration_ms: int | None = None
    try:
        spec = TransferInput(
            sandbox_id=sandbox_id,
            local_path=str(local_path),
            remote_path=remote_path,
            transfer_mode=mode,
        )
        if direction == "upload":
            result = provider.upload(spec)
        else:
            result = provider.download(spec)
        duration_ms = result.duration_ms
        sha256 = result.sha256
        transferred = result.size_bytes
        finished_at = utc_now_iso()
        if direction == "download":
            mismatch_reasons: list[str] = []
            if transferred != size_bytes:
                mismatch_reasons.append(f"字节数不一致（期望 {size_bytes}、实际 {transferred}）")
            if sha256 != expected_sha:
                mismatch_reasons.append(
                    f"sha256 不一致（期望 {expected_sha[:16]}…、实际 {str(sha256)[:16]}…）"
                )
            if mismatch_reasons:
                return make_sample(
                    header,
                    index,
                    _extra(direction, size_mib, transferred, mode, round_index, started_at, finished_at, sha256),
                    duration_ms=duration_ms,
                    success=False,
                    error_type="size_mismatch",
                    error_message="下载内容与上传内容不一致：" + "；".join(mismatch_reasons),
                )
        return make_sample(
            header,
            index,
            _extra(direction, size_mib, transferred, mode, round_index, started_at, finished_at, sha256),
            duration_ms=duration_ms,
            success=True,
        )
    except Exception as exc:  # noqa: BLE001
        _, message = safe_error(exc)
        finished_at = utc_now_iso()
        duration_ms = duration_ms if duration_ms is not None else _elapsed_ms(started)
        return make_sample(
            header,
            index,
            _extra(direction, size_mib, None, mode, round_index, started_at, finished_at, None),
            duration_ms=duration_ms,
            success=False,
            error_type=f"{direction}_failed",
            error_message=message,
        )


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
    on_sample=None,
) -> list[RawSample]:
    """按采样计划逐体积、逐轮采集；返回按采集顺序排列的样本列表。

    每轮的顺序固定为"建沙箱 → 上传一条 → 下载一条 → 销毁沙箱"，上传与下载
    各落一条样本（方向、通道、轮次相同，报告据此配对核验往返一致率）。建
    沙箱失败时该轮两个方向各落一条失败样本（error_type=sandbox_create_failed），
    继续下一轮——轮次是配对与统计的基本单位，跳轮会让事后对不上账。

    on_sample 给了就每产出一条样本调用一次——上传记录在上传完成时立刻回调，
    不等下载结束（下载最慢可能等 300 秒）；返回值仍是完整的样本列表，与回调
    过的样本内容、顺序一致。
    """
    samples: list[RawSample] = []

    def _emit(sample: RawSample) -> None:
        samples.append(sample)
        if on_sample is not None:
            on_sample(sample)

    index = 0
    # 计划里的分组是 方向 × 通道 × 体积；同一（体积, 通道）的上传组与下载组
    # 描述的是同一轮的两条记录，这里按（体积, 通道）合并后逐轮执行。
    collected: dict[tuple[int, str], dict] = {}
    for group in plan.groups:
        key = (int(group["size_mib"]), group["transfer_mode"])
        collected.setdefault(key, group)
    tmp_root = Path(tempfile.mkdtemp(prefix="p04-file-sync-"))
    try:
        for size_mib, mode in sorted(collected):
            group = collected[(size_mib, mode)]
            # 签名链接通道等对象存储桶就绪后实现：今天一条样本都不产，
            # 报告按"没有可行通道的样本"判无法判定（见模块 docstring）。
            if mode != "native_api":
                continue
            size_bytes = int(group["size_bytes"])
            raw_rounds = group.get("rounds")
            # 计划里写明 0 轮就是跑 0 轮；只有计划没写（缺键）才回退到参数默认值。
            rounds = params.file_sync_rounds if raw_rounds is None else int(raw_rounds)
            data = os.urandom(size_bytes)
            expected_sha = hashlib.sha256(data).hexdigest()
            source_path = tmp_root / f"src-{size_mib}mib.bin"
            source_path.write_bytes(data)
            for round_index in range(1, rounds + 1):
                remote_path = f"/tmp/p04-sync-{size_mib}mib-r{round_index}.bin"
                download_target = tmp_root / f"dst-{size_mib}mib-r{round_index}.bin"
                sandbox_id: str | None = None
                started = time.monotonic()
                index += 1
                upload_index = index
                index += 1
                download_index = index
                try:
                    try:
                        handle = provider.create(
                            CreateSandboxInput(
                                image_ref=None,
                                region=header.region,
                                timeout_seconds=params.max_instance_ttl_seconds,
                            )
                        )
                    except Exception as exc:  # noqa: BLE001
                        # 沙箱没建出来：这一轮上传与下载都无法发生，两个方向各落
                        # 一条失败样本，如实记账后继续下一轮。
                        _, message = safe_error(exc)
                        elapsed = _elapsed_ms(started)
                        _emit(make_sample(
                            header, upload_index,
                            _extra("upload", size_mib, None, mode, round_index, utc_now_iso(), utc_now_iso(), None),
                            duration_ms=elapsed, success=False,
                            error_type="sandbox_create_failed", error_message=message,
                        ))
                        _emit(make_sample(
                            header, download_index,
                            _extra("download", size_mib, None, mode, round_index, utc_now_iso(), utc_now_iso(), None),
                            duration_ms=elapsed, success=False,
                            error_type="sandbox_create_failed", error_message=message,
                        ))
                        continue
                    sandbox_id = handle.sandbox_id
                    upload_sample = _transfer_sample(
                        header, provider, upload_index, "upload", size_mib, size_bytes,
                        mode, round_index, sandbox_id, source_path, remote_path, expected_sha,
                    )
                    # 上传一完成就落盘：下载最慢可能等 300 秒，等下载结束再一起
                    # 写，中途中断会丢掉已经完成的上传样本。
                    _emit(upload_sample)
                    download_sample = _transfer_sample(
                        header, provider, download_index, "download", size_mib, size_bytes,
                        mode, round_index, sandbox_id, download_target, remote_path, expected_sha,
                    )
                finally:
                    _destroy_quietly(provider, sandbox_id)
                _emit(download_sample)
    finally:
        # 源文件与下载目标都在系统临时目录里，采集结束整目录删除（绝不写进
        # 代码仓库或结果根目录）。
        shutil.rmtree(tmp_root, ignore_errors=True)
    return samples
