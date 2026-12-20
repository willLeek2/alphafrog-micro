"""文件同步真实采集（trials.measure_file_sync.run）的行为检查。

提供方用脚本化的 FakeProvider（内存文件系统 + sha256 校验，记录调用）；
临时目录的创建位置也被记录下来，跑完断言已删除。全程无网络、无真实沙箱。
"""

import dataclasses
import hashlib
import os
import tempfile
from pathlib import Path

import pytest

from trials.errors import TrialError
from trials.measure_file_sync import SamplePlan, run
from trials.providers.base import (
    CreateSandboxInput,
    ExecInput,
    SandboxHandle,
    SandboxIdInput,
    SandboxStatus,
    TransferInput,
    TransferResult,
)
from trials.raw_record import RunHeader
from trials.trial_params import DEFAULT_TRIAL_PARAMS


def _header() -> RunHeader:
    return RunHeader(
        run_id="20261220T000000Z-abcdef",
        scenario="file_sync",
        provider="aliyun_agent_sandbox",
        region="cn-hangzhou",
        image=None,
        operator="tester",
        started_at="2026-12-20T00:00:00Z",
        params_snapshot={"source": "defaults"},
        results_root="/var/tmp/alphafrog-sandbox-trials/results",
    )


class FakeProvider:
    """脚本化提供方：内存文件系统，upload/download 真的搬运内容并算 sha256。"""

    name = "fake"

    def __init__(self, script=None):
        self.script = dict(script or {})
        self.calls: list = []
        self.created: list = []
        self.destroyed: list = []
        self.files: dict = {}  # 远端路径 → 内容
        self.download_corrupt = bool(self.script.get("download_corrupt"))

    def create(self, spec: CreateSandboxInput) -> SandboxHandle:
        self.calls.append(("create", spec.image_ref, spec.region, spec.timeout_seconds))
        behavior = self.script.get("create")
        if isinstance(behavior, Exception):
            raise behavior
        sandbox_id = f"sbx-{len(self.created) + 1}"
        self.created.append(sandbox_id)
        return SandboxHandle(
            sandbox_id=sandbox_id, provider="fake", region=spec.region, created_at="2026-12-20T00:00:00Z"
        )

    def exec(self, spec: ExecInput):
        raise AssertionError("文件同步测量不应执行命令")

    def upload(self, spec: TransferInput) -> TransferResult:
        self.calls.append(("upload", spec.sandbox_id, spec.remote_path))
        behavior = self.script.get("upload")
        if isinstance(behavior, Exception):
            raise behavior
        data = Path(spec.local_path).read_bytes()
        self.files[spec.remote_path] = data
        return TransferResult(
            sha256=hashlib.sha256(data).hexdigest(), size_bytes=len(data), duration_ms=7
        )

    def download(self, spec: TransferInput) -> TransferResult:
        self.calls.append(("download", spec.sandbox_id, spec.remote_path))
        behavior = self.script.get("download")
        if isinstance(behavior, BaseException):
            raise behavior
        if spec.remote_path not in self.files:
            raise TrialError(f"远端文件不存在：{spec.remote_path}")
        data = self.files[spec.remote_path]
        if self.download_corrupt:
            data = data + b"corrupted-tail"
        Path(spec.local_path).write_bytes(data)
        return TransferResult(
            sha256=hashlib.sha256(data).hexdigest(), size_bytes=len(data), duration_ms=9
        )

    def pause(self, spec: SandboxIdInput) -> None:
        raise AssertionError("文件同步测量不应暂停沙箱")

    def resume(self, spec: SandboxIdInput) -> SandboxHandle:
        raise AssertionError("文件同步测量不应恢复沙箱")

    def destroy(self, spec: SandboxIdInput) -> None:
        self.calls.append(("destroy", spec.sandbox_id))
        self.destroyed.append(spec.sandbox_id)

    def status(self, spec: SandboxIdInput) -> SandboxStatus:
        return SandboxStatus(state="running", raw={})


def _plan(size_mib=1, modes=("native_api",), rounds=2):
    """与真实 plan() 同构的采样计划（可控通道与轮数）。"""
    groups = []
    for mode in modes:
        for direction in ("upload", "download"):
            groups.append(
                {
                    "direction": direction,
                    "size_mib": size_mib,
                    "size_bytes": size_mib * 1024 * 1024,
                    "transfer_mode": mode,
                    "access_mode": "read_only" if direction == "download" else "write_only",
                    "rounds": rounds,
                    "sample_count": rounds,
                }
            )
    return SamplePlan(description="测试计划", groups=groups, total_samples=len(groups) * rounds)


def test_upload_and_download_per_round_with_full_extra_fields():
    provider = FakeProvider()
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2)
    )
    assert len(samples) == 4  # 每轮两条：上传一条、下载一条
    for index, sample in enumerate(samples, start=1):
        assert sample.sample_index == index
    upload_samples = [s for s in samples if s.extra["direction"] == "upload"]
    download_samples = [s for s in samples if s.extra["direction"] == "download"]
    assert len(upload_samples) == 2 and len(download_samples) == 2
    for sample in samples:
        extra = sample.extra
        assert sample.success is True
        assert extra["size_mib"] == 1
        assert extra["size_bytes"] == 1024 * 1024
        assert extra["transfer_mode"] == "native_api"
        # 只写/只读与方向一一对应。
        assert extra["access_mode"] == ("write_only" if extra["direction"] == "upload" else "read_only")
        assert extra["started_at"] and extra["finished_at"]
        assert extra["sha256"] and len(extra["sha256"]) == 64
        assert extra["round_index"] in (1, 2)
    # 同一轮的上传/下载 sha256 一致（往返校验通过）；轮次配对键齐全。
    for round_index in (1, 2):
        up = next(s for s in upload_samples if s.extra["round_index"] == round_index)
        down = next(s for s in download_samples if s.extra["round_index"] == round_index)
        assert up.extra["sha256"] == down.extra["sha256"]
    # 每轮一个新沙箱，远端路径带轮次，跑完都销毁了。
    assert provider.created == ["sbx-1", "sbx-2"]
    assert sorted(provider.destroyed) == ["sbx-1", "sbx-2"]
    remote_paths = sorted(call[2] for call in provider.calls if call[0] == "upload")
    assert remote_paths == ["/tmp/p04-sync-1mib-r1.bin", "/tmp/p04-sync-1mib-r2.bin"]


def test_sandbox_created_without_image_ref_leaves_template_to_provider():
    provider = FakeProvider()
    run(_header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1), _plan(rounds=1))
    # file_sync 没有 --image：创建时 image_ref=None，模板由提供方从环境变量
    # AF_TRIAL_SANDBOX_TEMPLATE 解析（见 check_aliyun_adapter）；测量这里不猜模板。
    assert provider.calls[0] == ("create", None, "cn-hangzhou", DEFAULT_TRIAL_PARAMS.max_instance_ttl_seconds)


def test_on_sample_called_once_per_record_in_order():
    # 逐条回调：每轮先上传后下载，回调顺序与返回列表一致，命令行据此逐条写盘。
    provider = FakeProvider()
    seen: list = []
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2),
        on_sample=seen.append,
    )
    assert [s.sample_index for s in seen] == [1, 2, 3, 4]
    assert [(s.extra["round_index"], s.extra["direction"]) for s in seen] == [
        (1, "upload"), (1, "download"), (2, "upload"), (2, "download"),
    ]
    assert all(a is b for a, b in zip(seen, samples))


def test_sha256_mismatch_recorded_as_size_mismatch():
    provider = FakeProvider(script={"download_corrupt": True})
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1), _plan(rounds=1)
    )
    download_sample = next(s for s in samples if s.extra["direction"] == "download")
    assert download_sample.success is False
    assert download_sample.error_type == "size_mismatch"
    assert "不一致" in download_sample.error_message
    assert download_sample.extra["sha256"]  # 收到内容的 sha256 如实落盘
    assert download_sample.duration_ms is not None
    # 上传一条本身是成功的。
    upload_sample = next(s for s in samples if s.extra["direction"] == "upload")
    assert upload_sample.success is True


def test_upload_failure_still_records_and_continues_next_round():
    provider = FakeProvider(script={"upload": TrialError("上传失败（开发包连接中断）")})
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2)
    )
    assert len(samples) == 4  # 上传失败不终止：两轮各两条记录照落
    for round_index in (1, 2):
        up = next(s for s in samples if s.extra["direction"] == "upload" and s.extra["round_index"] == round_index)
        down = next(s for s in samples if s.extra["direction"] == "download" and s.extra["round_index"] == round_index)
        assert up.success is False and up.error_type == "upload_failed"
        assert "上传失败" in up.error_message
        # 上传失败后远端没有文件，同轮下载按它自己的失败如实记录。
        assert down.success is False and down.error_type == "download_failed"
        assert "远端文件不存在" in down.error_message
    assert provider.created == ["sbx-1", "sbx-2"]  # 每轮照常建新沙箱
    assert sorted(provider.destroyed) == ["sbx-1", "sbx-2"]


def test_sandbox_create_failure_records_both_directions_and_continues():
    provider = FakeProvider(script={"create": TrialError("创建失败（配额不足）")})
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2)
    )
    assert len(samples) == 4
    for sample in samples:
        assert sample.success is False
        assert sample.error_type == "sandbox_create_failed"
        assert "创建失败" in sample.error_message
    assert provider.created == [] and provider.destroyed == []


def test_presigned_url_mode_skipped_until_bucket_ready():
    # 50 兆字节档计划里 presigned_url 一条样本都不产：桶未就绪，报告判无法判定。
    provider = FakeProvider()
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1),
        _plan(size_mib=50, modes=("native_api", "presigned_url"), rounds=1),
    )
    assert len(samples) == 2  # 只有 native_api 的上传/下载两条
    assert all(s.extra["transfer_mode"] == "native_api" for s in samples)
    assert all(s.extra["size_mib"] == 50 for s in samples)


def test_data_generated_once_per_size_and_shared_across_rounds():
    # 源文件按体积生成一次：两轮上传的 sha256 相同（同一份测试数据）。
    provider = FakeProvider()
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2)
    )
    shas = {s.extra["sha256"] for s in samples if s.extra["direction"] == "upload"}
    assert len(shas) == 1


def test_temp_files_are_deleted_after_run(monkeypatch):
    # 记录测量用的临时目录，跑完断言整目录已删除（绝不留在系统临时目录外）。
    created_dirs: list = []
    original_mkdtemp = tempfile.mkdtemp

    def tracking_mkdtemp(*args, **kwargs):
        path = original_mkdtemp(*args, **kwargs)
        created_dirs.append(path)
        return path

    monkeypatch.setattr("trials.measure_file_sync.tempfile.mkdtemp", tracking_mkdtemp)
    provider = FakeProvider()
    run(_header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1), _plan(rounds=1))
    assert len(created_dirs) == 1
    assert os.path.isdir("/tmp") and not os.path.exists(created_dirs[0])


def test_unknown_transfer_mode_group_is_skipped_not_crashed():
    # 计划里出现既不是 native_api 也不是今日实现的通道时：跳过、不产样本、不报错
    # （与"桶未就绪不采集"同一处理方式）。
    provider = FakeProvider()
    samples = run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1),
        _plan(size_mib=1, modes=("presigned_url",), rounds=1),
    )
    assert samples == []


def test_upload_record_is_emitted_before_download_starts():
    # 上传记录在上传完成那一刻就回调：回调上传样本时下载还没开始——否则下载
    # 最慢要等 300 秒，中途中断会丢掉已经完成的上传记录。
    provider = FakeProvider()
    snapshots: list = []

    def on_sample(sample):
        if sample.extra["direction"] == "upload":
            snapshots.append([name for name, *_ in provider.calls])

    run(
        _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=2), _plan(rounds=2),
        on_sample=on_sample,
    )
    assert len(snapshots) == 2
    for names in snapshots:
        assert names[-1] == "upload"  # 回调上传样本时，最近一次厂商调用就是这次上传


def test_interrupt_during_download_keeps_completed_upload_record():
    # 下载阶段被中断（这里是键盘中断）：已回调的上传记录仍在，沙箱仍被销毁。
    provider = FakeProvider(script={"download": KeyboardInterrupt("模拟下载阶段被中断")})
    seen: list = []
    with pytest.raises(KeyboardInterrupt):
        run(
            _header(), provider, dataclasses.replace(DEFAULT_TRIAL_PARAMS, file_sync_rounds=1), _plan(rounds=1),
            on_sample=seen.append,
        )
    assert [(s.extra["round_index"], s.extra["direction"], s.success) for s in seen] == [(1, "upload", True)]
    assert provider.destroyed == ["sbx-1"]
