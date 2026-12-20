"""冷启动真实采集（trials.measure_cold_start.run）的行为检查。

提供方用脚本化的 FakeProvider（记录调用、按脚本返回，不起沙箱）；轮询间隔
与暂停停留时间这两个模块常量在测试里改成 0，全程无真实等待。
"""

import dataclasses
import re

import pytest

from trials.errors import TrialError
from trials.measure_cold_start import SamplePlan, run
from trials import measure_cold_start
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

TEMPLATE = "tpl-ho5f4638c8aps8eddk8a"


@pytest.fixture(autouse=True)
def no_waiting(monkeypatch):
    # 轮询间隔与暂停停留时间改成 0：测试里不做任何真实等待。
    monkeypatch.setattr(measure_cold_start, "READYNESS_POLL_INTERVAL_SECONDS", 0)
    monkeypatch.setattr(measure_cold_start, "PAUSE_HOLD_SECONDS", 0)


def _header() -> RunHeader:
    return RunHeader(
        run_id="20261220T000000Z-abcdef",
        scenario="cold_start",
        provider="aliyun_agent_sandbox",
        region="cn-hangzhou",
        image=TEMPLATE,
        operator="tester",
        started_at="2026-12-20T00:00:00Z",
        params_snapshot={"source": "defaults"},
        results_root="/var/tmp/alphafrog-sandbox-trials/results",
    )


class FakeProvider:
    """脚本化提供方：记录每次调用；exec 模拟 printf 写文件与 cat 读文件。"""

    name = "fake"

    def __init__(self, script=None):
        self.script = dict(script or {})
        self.calls: list = []
        self.created: list = []
        self.destroyed: list = []
        self.files: dict = {}  # 远端路径 → 内容（printf/cat 的内存沙箱）
        self._paused = False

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
        self.calls.append(("exec", spec.sandbox_id, tuple(spec.command)))
        behavior = self.script.get("exec")
        if isinstance(behavior, Exception):
            raise behavior
        remaining = int(self.script.get("exec_raises_first", 0))
        if remaining:
            # 模拟"命令通道还没起来，执行调用本身抛错"：前 N 次抛，之后正常。
            self.script["exec_raises_first"] = remaining - 1
            raise TrialError("在沙箱执行命令失败（ConnectionError）：连接被拒绝")
        exit_code = int(self.script.get("exec_exit_code", 0))
        stdout = ""
        command = spec.command
        if command[:1] == ["sh"] and len(command) >= 3:
            match = re.match(r"printf '%s' '([^']*)' > '([^']*)'", command[2])
            if match:
                self.files[match.group(2)] = match.group(1)
        elif command[:1] == ["cat"] and len(command) >= 2:
            path = command[1]
            if path not in self.files:
                exit_code = 1
            elif self.script.get("marker_corrupt") and self._paused:
                # 模拟"恢复后标记文件内容变了"：只影响暂停之后的读回。
                stdout = "tampered"
            elif self.script.get("marker_corrupt_always"):
                # 模拟"沙箱文件系统不可用"：暂停之前的立即读回就不一致。
                stdout = "tampered"
            else:
                stdout = self.files[path]
        return type("ExecResultLike", (), {"exit_code": exit_code, "stdout": stdout, "stderr": "", "duration_ms": 1})

    def upload(self, spec: TransferInput) -> TransferResult:
        self.calls.append(("upload", spec.sandbox_id, spec.remote_path))
        return TransferResult(sha256=None, size_bytes=0, duration_ms=1)

    def download(self, spec: TransferInput) -> TransferResult:
        self.calls.append(("download", spec.sandbox_id, spec.remote_path))
        return TransferResult(sha256=None, size_bytes=0, duration_ms=1)

    def pause(self, spec: SandboxIdInput) -> None:
        self.calls.append(("pause", spec.sandbox_id))
        behavior = self.script.get("pause")
        if isinstance(behavior, BaseException):
            raise behavior
        self._paused = True
        if self.script.get("pause_clears_files"):
            self.files.clear()

    def resume(self, spec: SandboxIdInput) -> SandboxHandle:
        self.calls.append(("resume", spec.sandbox_id))
        behavior = self.script.get("resume")
        if isinstance(behavior, Exception):
            raise behavior
        return SandboxHandle(
            sandbox_id=spec.sandbox_id, provider="fake", region="cn-hangzhou", created_at="2026-12-20T00:00:01Z"
        )

    def destroy(self, spec: SandboxIdInput) -> None:
        self.calls.append(("destroy", spec.sandbox_id))
        self.destroyed.append(spec.sandbox_id)

    def status(self, spec: SandboxIdInput) -> SandboxStatus:
        return SandboxStatus(state="running", raw={})


def _plan(cases=("warm_template_create", "pause_resume", "cold_create_no_cache"), sample_count=1):
    """与真实 plan() 同构的采样计划（可控样本数）。"""
    groups = [
        {"case": case, "image_ref": TEMPLATE, "image_size_gib": 1.0, "sample_count": sample_count}
        for case in cases
    ]
    return SamplePlan(description="测试计划", groups=groups, total_samples=len(groups) * sample_count)


def test_warm_template_create_samples_shape_and_duration_semantics():
    provider = FakeProvider()
    params = dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=2)
    samples = run(_header(), provider, params, _plan(cases=("warm_template_create",), sample_count=2))
    assert len(samples) == 2
    for index, sample in enumerate(samples, start=1):
        assert sample.sample_index == index
        assert sample.success is True
        assert sample.error_type is None
        # duration_ms 的统计定义 = ready_ms（从发起创建到第一条命令成功）。
        assert sample.duration_ms == sample.extra["ready_ms"]
        assert sample.extra["case"] == "warm_template_create"
        assert sample.extra["image_ref"] == TEMPLATE
        assert sample.extra["image_size_gib"] is None  # 与 1/3 GiB 档互不混淆
        assert sample.extra["create_ms"] >= 1  # 成功耗时至少记 1 毫秒，不会被报告当成缺耗时
        assert sample.extra["ready_ms"] >= sample.extra["create_ms"]
        assert sample.extra["sandbox_id"] == f"sbx-{index}"
        assert sample.extra["pause_ms"] is None  # 这组不涉及暂停
    # 每个样本都创建过沙箱、就绪探测用的是 true、最后都销毁了。
    assert provider.created == ["sbx-1", "sbx-2"]
    assert ("exec", "sbx-1", ("true",)) in provider.calls
    assert sorted(provider.destroyed) == ["sbx-1", "sbx-2"]


def test_pause_resume_sample_records_all_stages_and_marker_survival():
    provider = FakeProvider()
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    assert len(samples) == 1
    sample = samples[0]
    assert sample.success is True
    assert sample.error_type is None
    # duration_ms 的统计定义 = resume_ms（从发起恢复到恢复后第一条命令成功）。
    assert sample.duration_ms == sample.extra["resume_ms"]
    extra = sample.extra
    assert extra["case"] == "pause_resume"
    assert extra["image_size_gib"] is None
    assert extra["create_ms"] is not None and extra["ready_ms"] is not None
    assert extra["pause_ms"] is not None and extra["resume_ms"] is not None
    assert extra["file_survived"] is True  # 标记文件在暂停恢复后仍在
    assert extra["sandbox_id"] == "sbx-1"
    # 调用顺序：创建 → 就绪探测 → 写标记 → 读标记 → 暂停 → 恢复 → 探测 → 读标记 → 销毁。
    names = [name for name, *_ in provider.calls]
    assert names == [
        "create", "exec", "exec", "exec", "pause", "resume", "exec", "exec", "destroy",
    ]
    # 写标记的远端路径按样本序号命名，内容是随机十六进制串。
    marker_paths = [path for path in provider.files]
    assert marker_paths == ["/tmp/p04-marker-1"]
    assert re.fullmatch(r"[0-9a-f]{32}", provider.files[marker_paths[0]])


def test_create_failure_records_failed_sample_and_still_destroys():
    provider = FakeProvider(script={"create": TrialError("创建失败（开发包返回配额错误）")})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("warm_template_create",)),
    )
    assert len(samples) == 1
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "create_failed"
    assert "创建失败" in sample.error_message  # TrialError 的消息原样落盘（已是中文）
    assert sample.duration_ms is not None  # 记到失败那一刻的耗时
    assert sample.extra["sandbox_id"] is None
    # 没建出沙箱就无从销毁：销毁动作只发生在确有实例时。
    assert provider.destroyed == []


def test_readiness_failure_after_polling_attempts():
    provider = FakeProvider(script={"exec_exit_code": 1})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("warm_template_create",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "readiness_failed"
    assert "就绪探测" in sample.error_message
    # 探测了 READYNESS_MAX_ATTEMPTS 次仍然失败。
    exec_calls = [call for call in provider.calls if call[0] == "exec"]
    assert len(exec_calls) == measure_cold_start.READYNESS_MAX_ATTEMPTS
    assert provider.destroyed == ["sbx-1"]  # 失败样本同样要销毁沙箱


def test_pause_failure_records_pause_failed_and_still_destroys():
    provider = FakeProvider(script={"pause": TrialError("暂停失败（开发包超时）")})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "pause_failed"
    assert "暂停失败" in sample.error_message
    assert sample.extra["pause_ms"] is None
    assert sample.extra["resume_ms"] is None
    assert sample.extra["file_survived"] is None
    assert sample.duration_ms is not None
    assert provider.destroyed == ["sbx-1"]  # 失败也要销毁，不留泄漏实例


def test_resume_failure_records_resume_failed_and_still_destroys():
    provider = FakeProvider(script={"resume": TrialError("恢复失败（实例不存在）")})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "resume_failed"
    assert "恢复失败" in sample.error_message
    assert sample.extra["pause_ms"] is not None  # 暂停已成功发生
    assert sample.extra["resume_ms"] is None
    assert provider.destroyed == ["sbx-1"]


def test_marker_readback_mismatch_before_pause_is_marker_failed():
    # 暂停之前标记文件就写不进/读不回：这是沙箱文件系统的问题，归因成
    # marker_failed，不能算到暂停或恢复头上。
    provider = FakeProvider(script={"marker_corrupt_always": True})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "marker_failed"
    assert "标记文件" in sample.error_message
    assert sample.extra["pause_ms"] is None  # 还没走到暂停
    assert provider.destroyed == ["sbx-1"]


def test_marker_loss_after_resume_counts_as_resume_failed():
    # 恢复后标记文件内容不一致：按提供方接口的约定视为恢复失败，如实落盘。
    provider = FakeProvider(script={"marker_corrupt": True})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "resume_failed"
    assert "标记文件" in sample.error_message
    assert sample.extra["file_survived"] is False
    assert sample.extra["resume_ms"] is not None  # 恢复本身完成了
    assert provider.destroyed == ["sbx-1"]


def test_no_cache_case_yields_no_samples_until_images_ready():
    # 全量计划（三种 case）里 cold_create_no_cache 一条样本都不产：1/3 GiB
    # 镜像未就绪，报告对这条验收线判"无法判定"。
    provider = FakeProvider()
    samples = run(_header(), provider, DEFAULT_TRIAL_PARAMS, _plan())
    assert samples, "其他两种 case 应正常采集"
    assert all(sample.extra["case"] != "cold_create_no_cache" for sample in samples)
    assert len(samples) == 2


def test_unknown_case_in_plan_is_rejected():
    provider = FakeProvider()
    bad_plan = SamplePlan(
        description="坏计划",
        groups=[{"case": "typo_case", "image_ref": TEMPLATE, "sample_count": 1}],
        total_samples=1,
    )
    with pytest.raises(TrialError, match="未知的冷启动采集 case"):
        run(_header(), provider, DEFAULT_TRIAL_PARAMS, bad_plan)


def test_group_without_image_ref_is_rejected():
    provider = FakeProvider()
    bad_plan = SamplePlan(
        description="缺镜像计划",
        groups=[{"case": "warm_template_create", "sample_count": 1}],
        total_samples=1,
    )
    # 计划分组与运行头部都没有镜像引用（正常由命令行 --image 保证非空）时才会报错。
    header = _header()
    header.image = None
    with pytest.raises(TrialError, match="镜像引用"):
        run(header, provider, DEFAULT_TRIAL_PARAMS, bad_plan)


def test_real_plan_collects_each_bucket_independent_case_once():
    # 真实 plan() 按两个体积档各列一组 warm/pause；这两种 case 与镜像体积无关，
    # run() 只采第一组：每组 2 次 → 共 4 条（2 条 warm + 2 条 pause），不是 8 条。
    # 翻倍既多花时间和费用，也对不上计划里写的样本数。
    params = dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=2)
    real_plan = measure_cold_start.plan(params, image_ref=TEMPLATE)
    assert len(real_plan.groups) == 6  # 2 档 × 3 种 case，计划本身不变
    provider = FakeProvider()
    samples = run(_header(), provider, params, real_plan)
    assert [s.extra["case"] for s in samples] == ["warm_template_create"] * 2 + ["pause_resume"] * 2
    assert [s.sample_index for s in samples] == [1, 2, 3, 4]
    assert len(provider.created) == 4
    assert sorted(provider.destroyed) == sorted(provider.created)
    assert "各 2 次" in real_plan.description


def test_on_sample_called_once_per_sample_in_order():
    # 逐条回调：每产出一条样本调用一次，顺序与返回列表一致，命令行据此逐条写盘。
    provider = FakeProvider()
    seen: list = []
    samples = run(
        _header(),
        provider,
        DEFAULT_TRIAL_PARAMS,
        _plan(cases=("warm_template_create", "pause_resume"), sample_count=2),
        on_sample=seen.append,
    )
    assert [s.sample_index for s in seen] == [1, 2, 3, 4]
    assert all(a is b for a, b in zip(seen, samples))


def test_readiness_polling_continues_when_exec_raises_transient_error():
    # 命令通道没起来时，执行调用本身会抛错（连接被拒、超时）：前两次探测抛错、
    # 第三次成功——样本成功，就绪耗时从 t0 起算，探测共三次（不是第一次就放弃）。
    provider = FakeProvider(script={"exec_raises_first": 2})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("warm_template_create",)),
    )
    sample = samples[0]
    assert sample.success is True
    assert sample.duration_ms == sample.extra["ready_ms"]
    assert sample.extra["ready_ms"] >= 1
    assert len([call for call in provider.calls if call[0] == "exec"]) == 3
    assert provider.destroyed == ["sbx-1"]


def test_readiness_failure_reports_last_probe_error():
    # 每次探测都抛错：用满探测次数后才判失败，消息带最后一次的错误（已脱敏），
    # 而不是把第一次的异常直接当成样本结果。
    provider = FakeProvider(script={"exec": TrialError("执行命令失败（CommandExitException）：命令退出码 127")})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("warm_template_create",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "readiness_failed"
    assert "最后一次" in sample.error_message and "127" in sample.error_message
    assert len([call for call in provider.calls if call[0] == "exec"]) == measure_cold_start.READYNESS_MAX_ATTEMPTS
    assert provider.destroyed == ["sbx-1"]


def test_marker_missing_after_resume_is_recorded_as_not_survived():
    # 恢复后标记文件不在了：读命令以非零退出码结束 → _read_marker 报错。这一轮
    # 要记 file_survived=False（核对过、未保留）并判恢复失败，不能停在空值——
    # 否则事后分不清"没核对"和"核对过但不一致"。
    provider = FakeProvider(script={"pause_clears_files": True})
    samples = run(
        _header(),
        provider,
        dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
        _plan(cases=("pause_resume",)),
    )
    sample = samples[0]
    assert sample.success is False
    assert sample.error_type == "resume_failed"
    assert "读取标记文件失败" in sample.error_message
    assert sample.extra["file_survived"] is False
    assert sample.extra["resume_ms"] is not None  # 恢复本身完成了，核对才发现文件没了
    assert provider.destroyed == ["sbx-1"]


def test_pause_resume_destroys_sandbox_even_when_interrupted():
    # 暂停之后被键盘中断（KeyboardInterrupt 不是 Exception 的子类，不会被记成
    # 样本）：finally 里的销毁仍要执行——已暂停实例的到期自动销毁计时是挂起
    # 的，漏一次销毁就留下一个持续残留的实例。
    provider = FakeProvider(script={"pause": KeyboardInterrupt("模拟暂停阶段被中断")})
    with pytest.raises(KeyboardInterrupt):
        run(
            _header(),
            provider,
            dataclasses.replace(DEFAULT_TRIAL_PARAMS, cold_start_sample_count=1),
            _plan(cases=("pause_resume",)),
        )
    assert provider.destroyed == ["sbx-1"]
