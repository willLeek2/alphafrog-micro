"""命令行主流程（trials.run_trial）的端到端检查。

方式：进程内调用 run_trial.main(argv)，用 monkeypatch 替换测量注册表里的
真实测量（注入返回 2 条样本的假测量），提供方用真实实现但把只读探测打桩、
钥匙换成假值——命令行全程不发生任何网络请求与真实沙箱操作。
"""

import json
import types

import pytest

from trials import run_trial
from trials.providers import aliyun_agent_sandbox
from trials.raw_record import ColdStartExtra, FileSyncExtra, make_sample
from trials.trial_params import DEFAULT_TRIAL_PARAMS


class FakeMeasure:
    """假测量模块：plan 可执行，run 返回 2 条合成样本。"""

    SCENARIO = "cold_start"

    def __init__(self):
        self.captured_params = []

    def plan(self, params, *, image_ref=None, data_size_mib=None, concurrency=None):
        return types.SimpleNamespace(description="假采样计划", groups=[], total_samples=2)

    def run(self, header, provider, params, plan, on_sample=None):
        self.captured_params.append(params)
        samples = []
        for index in (1, 2):
            extra = ColdStartExtra(
                case="warm_template_create",
                image_ref="registry/af:v1",
                image_size_gib=1.0,
                create_ms=900 + index,
                ready_ms=950 + index,
                sandbox_id=f"sbx-{index}",
            )
            sample = make_sample(header, index, extra, duration_ms=950 + index, success=True)
            samples.append(sample)
            if on_sample is not None:
                on_sample(sample)
        return samples


class StubMeasure:
    """占位假测量：run 抛 NotImplementedError，模拟还没实现的场景。"""

    SCENARIO = "cold_start"

    def plan(self, params, *, image_ref=None, data_size_mib=None, concurrency=None):
        return types.SimpleNamespace(description="占位计划", groups=[], total_samples=1)

    def run(self, header, provider, params, plan, on_sample=None):
        raise NotImplementedError("待试验环境：占位测量")


@pytest.fixture
def cli_env(monkeypatch, tmp_path):
    results_root = tmp_path / "results"
    results_root.mkdir()
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "trial")
    monkeypatch.setenv("AF_TRIAL_OPERATOR", "tester")
    # 提供方守卫需要一把钥匙，但测试绝不碰网络：给假值、把只读探测打桩成 200。
    monkeypatch.setenv("E2B_API_KEY", "cli-test-key-not-real")
    monkeypatch.setattr(aliyun_agent_sandbox, "_probe_sandboxes", lambda api_url, api_key: 200)
    monkeypatch.delenv("AF_TRIAL_NACOS_ADDRESS", raising=False)
    monkeypatch.delenv("AF_TRIAL_RUNNER_REGION", raising=False)
    monkeypatch.delenv("AF_TRIAL_SANDBOX_TEMPLATE", raising=False)
    # 测试要和宿主机的环境标识无关：宿主机若恰好设了任何带 prod 的环境变量，
    # "反向生产检查"会先于被测行为触发，所以这里统一清掉。
    for name in ("AF_ENV", "APP_ENV", "DEPLOY_ENV", "ALPHAFROG_ENV", "SPRING_PROFILES_ACTIVE"):
        monkeypatch.delenv(name, raising=False)
    # 测试要和宿主机的代理设置无关：开发机上常设 http_proxy/https_proxy，
    # 不清掉的话"沙箱接入点必须直连"的守卫会先于被测行为触发。
    for name in ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "all_proxy", "ALL_PROXY", "no_proxy", "NO_PROXY"):
        monkeypatch.delenv(name, raising=False)
    return results_root


def _argv(results_root, out_name="run-1", **extra):
    args = [
        "--provider", "aliyun_agent_sandbox",
        "--scenario", "cold_start",
        "--output-dir", str(results_root / out_name),
        "--region", "cn-beijing",
        "--image", "registry/af:v1",
        "--confirm-trial-only",
    ]
    for key, value in extra.items():
        args += [key, value]
    return args


def test_happy_path_writes_all_artifacts_and_prints_summary(cli_env, monkeypatch, capsys):
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env))

    assert code == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["scenario"] == "cold_start"
    assert header["provider"] == "aliyun_agent_sandbox"
    assert header["operator"] == "tester"
    assert header["environment"] == "trial"
    assert header["params_snapshot"]["source"] == "defaults"

    samples_lines = (output_dir / "samples.jsonl").read_text(encoding="utf-8").strip().splitlines()
    assert len(samples_lines) == 2
    first_sample = json.loads(samples_lines[0])
    assert first_sample["scenario"] == "cold_start"
    assert first_sample["extra"]["case"] == "warm_template_create"

    report = json.loads((output_dir / "report.json").read_text(encoding="utf-8"))
    assert report["measurements"][0]["sample_count"] == 2
    assert (output_dir / "report.md").exists()

    stdout = capsys.readouterr().out.strip()
    summary = json.loads(stdout)
    assert summary["run_id"] == header["run_id"]
    assert summary["scenario"] == "cold_start"
    assert summary["success_count"] == 2
    assert summary["failure_count"] == 0
    assert summary["raw_record_path"].endswith("samples.jsonl")
    assert summary["report_path"].endswith("report.json")
    # stdout 只允许那一行汇总 JSON，不夹带其他输出。
    assert len(stdout.splitlines()) == 1


def test_missing_confirm_flag_exit_2_and_no_files_written(cli_env, capsys):
    args = [
        "--provider", "aliyun_agent_sandbox",
        "--scenario", "cold_start",
        "--output-dir", str(cli_env / "run-1"),
        "--region", "cn-beijing",
        "--image", "registry/af:v1",
        # 故意不带 --confirm-trial-only
    ]
    code = run_trial.main(args)
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--confirm-trial-only" in payload["error"]
    # 守卫在任何写盘之前：结果根目录下不应该出现任何东西。
    assert list(cli_env.iterdir()) == []


def test_image_on_non_cold_start_scenario_exit_2(cli_env, capsys):
    args = [
        "--provider", "aliyun_agent_sandbox",
        "--scenario", "file_sync",
        "--output-dir", str(cli_env / "run-1"),
        "--region", "cn-beijing",
        "--data-size-mib", "1",
        "--image", "registry/af:v1",  # file_sync 不允许带 --image
        "--confirm-trial-only",
    ]
    code = run_trial.main(args)
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--image" in payload["error"]


def test_data_size_mib_on_wrong_scenario_exit_2(cli_env, capsys):
    code = run_trial.main(_argv(cli_env, **{"--data-size-mib": "1"}))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--data-size-mib" in payload["error"]


def test_unknown_provider_exit_2(cli_env):
    args = [
        "--provider", "not_a_provider",
        "--scenario", "cold_start",
        "--output-dir", str(cli_env / "run-1"),
        "--region", "cn-beijing",
        "--image", "registry/af:v1",
        "--confirm-trial-only",
    ]
    # argparse 的 choices 校验直接以退出码 2 结束进程。
    with pytest.raises(SystemExit) as exc_info:
        run_trial.main(args)
    assert exc_info.value.code == 2


def test_measure_crash_exit_3_keeps_partial_records(cli_env, monkeypatch, capsys):
    # 测量阶段抛非 TrialError（以仍处占位的假测量模拟）：退出码 3，已写的
    # header.json 原样保留，报告不出现。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": StubMeasure()})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env))
    assert code == 3
    payload = json.loads(capsys.readouterr().err.strip())
    assert payload["error_type"] == "NotImplementedError"
    # 非 TrialError 的异常消息必须脱敏为固定占位文本。
    assert payload["error"] == "见部署配置"
    # header.json 已写出（守卫已通过、流程已开始），但报告绝不允许出现。
    assert (output_dir / "header.json").exists()
    assert not (output_dir / "report.json").exists()
    samples_path = output_dir / "samples.jsonl"
    assert not samples_path.exists() or samples_path.read_text(encoding="utf-8").strip() == ""
    # 第一次以退出码 3 中断后，对同一目录第二次运行必须被拦截：退出码 2、
    # 错误消息说明目录非空，上一次的运行头记录一个字节都不能变。
    header_before = (output_dir / "header.json").read_bytes()
    assert run_trial.main(_argv(cli_env)) == 2
    payload2 = json.loads(capsys.readouterr().err.strip())
    assert "输出目录已存在且非空" in payload2["error"]
    assert "header.json" in payload2["error"]
    assert (output_dir / "header.json").read_bytes() == header_before


def test_missing_image_on_cold_start_exit_2(cli_env, capsys):
    args = [
        "--provider", "aliyun_agent_sandbox",
        "--scenario", "cold_start",
        "--output-dir", str(cli_env / "run-1"),
        "--region", "cn-beijing",
        "--confirm-trial-only",
        # 缺 --image
    ]
    code = run_trial.main(args)
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--image" in payload["error"]


def test_operator_defaults_to_unknown(cli_env, monkeypatch):
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    monkeypatch.delenv("AF_TRIAL_OPERATOR", raising=False)
    output_dir = cli_env / "run-1"
    assert run_trial.main(_argv(cli_env)) == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["operator"] == "unknown"


def test_proxy_without_no_proxy_exit_2_and_no_files_written(cli_env, monkeypatch, capsys):
    # 测试机设了代理却没把沙箱域名排除：在任何写盘之前拒绝，退出码 2，结果目录保持为空。
    monkeypatch.setenv("https_proxy", "http://127.0.0.1:7890")
    code = run_trial.main(_argv(cli_env))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "NO_PROXY" in payload["error"] and "sandbox.aliyuncs.com" in payload["error"]
    assert list(cli_env.iterdir()) == []


def test_proxy_with_no_proxy_covering_sandbox_proceeds(cli_env, monkeypatch, capsys):
    # NO_PROXY 覆盖沙箱域名时代理设置不再拦截，流程走到测量（注入抛
    # NotImplementedError 的占位假测量 → 退出码 3）。
    monkeypatch.setenv("https_proxy", "http://127.0.0.1:7890")
    monkeypatch.setenv("NO_PROXY", "localhost,.sandbox.aliyuncs.com")
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": StubMeasure()})
    code = run_trial.main(_argv(cli_env))
    assert code == 3
    payload = json.loads(capsys.readouterr().err.strip())
    assert payload["error_type"] == "NotImplementedError"


def test_production_env_var_rejected_before_any_write(cli_env, monkeypatch, capsys):
    # 反向守卫：宿主机环境变量带生产标识（APP_ENV=production）就在任何写盘之前拒绝。
    monkeypatch.setenv("APP_ENV", "production")
    code = run_trial.main(_argv(cli_env))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "检测到生产环境标识" in payload["error"]
    assert "APP_ENV=production" in payload["error"]
    # 守卫在任何写盘之前：结果根目录下不应该出现任何东西。
    assert list(cli_env.iterdir()) == []


def test_spring_profile_with_prod_token_rejected(cli_env, monkeypatch, capsys):
    # Spring 的 profile 可以是组合值（prod,mysql），只要包含 prod 就要拦。
    monkeypatch.setenv("SPRING_PROFILES_ACTIVE", "prod,mysql")
    code = run_trial.main(_argv(cli_env))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "SPRING_PROFILES_ACTIVE=prod,mysql" in payload["error"]
    assert list(cli_env.iterdir()) == []


def test_param_warnings_written_to_header_and_stderr(cli_env, monkeypatch, capsys):
    # 配置里的未知键警告不能丢：既写进运行头部（param_warnings），也在 stderr
    # 输出一行 {"warnings": [...]}；无警告时不输出这一行。
    warnings = ["忽略未知的试验配置项：typoCount（sandbox-trial.json 只认 [...]）"]

    def fake_load_trial_params():
        return DEFAULT_TRIAL_PARAMS, warnings

    monkeypatch.setattr(run_trial, "load_trial_params", fake_load_trial_params)
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env))

    assert code == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["param_warnings"] == warnings
    stderr_lines = capsys.readouterr().err.strip().splitlines()
    assert len(stderr_lines) == 1
    emitted = json.loads(stderr_lines[0])
    assert emitted == {"warnings": warnings}


def test_param_warnings_absent_means_no_stderr_line(cli_env, monkeypatch, capsys):
    # 无警告时不输出 {"warnings": ...} 行：stderr 应该是空的。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env))
    assert code == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["param_warnings"] == []
    assert capsys.readouterr().err == ""


def test_runner_region_and_host_recorded_in_header_and_report(cli_env, monkeypatch, capsys):
    # 运行机地域来自 AF_TRIAL_RUNNER_REGION、主机名来自 socket.gethostname()，
    # 都要进运行头部与报告；与沙箱地域不同时，结论要提醒耗时含跨地域网络。
    monkeypatch.setenv("AF_TRIAL_RUNNER_REGION", "cn-hangzhou")
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env))  # --region 是 cn-beijing

    assert code == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["runner_region"] == "cn-hangzhou"
    assert header["runner_host"]  # 主机名非空（本机 socket.gethostname()）
    report = json.loads((output_dir / "report.json").read_text(encoding="utf-8"))
    assert report["runner_region"] == "cn-hangzhou"
    assert report["runner_host"] == header["runner_host"]
    assert "试验运行机在 cn-hangzhou、沙箱在 cn-beijing" in report["conclusion"]["runner_region_note"]
    markdown = (output_dir / "report.md").read_text(encoding="utf-8")
    assert "跨地域" in markdown


def test_runner_region_defaults_to_unknown(cli_env, monkeypatch, capsys):
    # 未设置 AF_TRIAL_RUNNER_REGION：运行机地域记 unknown，结论说明地域背景无法判断。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    output_dir = cli_env / "run-1"
    assert run_trial.main(_argv(cli_env)) == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["runner_region"] == "unknown"
    report = json.loads((output_dir / "report.json").read_text(encoding="utf-8"))
    assert "运行机地域未声明" in report["conclusion"]["runner_region_note"]


class FakeFileSyncMeasure:
    """文件同步假测量：记录收到的参数，返回 1 条合成样本。"""

    SCENARIO = "file_sync"

    def __init__(self):
        self.captured_params = []

    def plan(self, params, *, image_ref=None, data_size_mib=None, concurrency=None):
        return types.SimpleNamespace(description="假采样计划", groups=[], total_samples=1)

    def run(self, header, provider, params, plan, on_sample=None):
        self.captured_params.append(params)
        extra = FileSyncExtra(
            direction="upload",
            size_mib=1,
            size_bytes=1024 * 1024,
            transfer_mode="native_api",
            access_mode="write_only",
            started_at=None,
            finished_at=None,
            sha256=None,
            round_index=1,
        )
        sample = make_sample(header, 1, extra, duration_ms=5, success=True)
        if on_sample is not None:
            on_sample(sample)
        return [sample]


def _file_sync_argv(results_root, out_name="run-1", **extra):
    args = [
        "--provider", "aliyun_agent_sandbox",
        "--scenario", "file_sync",
        "--output-dir", str(results_root / out_name),
        "--region", "cn-beijing",
        "--data-size-mib", "1",
        "--confirm-trial-only",
    ]
    for key, value in extra.items():
        args += [key, value]
    return args


def test_sample_count_override_reaches_measure_and_header(cli_env, monkeypatch, capsys):
    # --sample-count 3：生效值要传进测量，并写进运行头部（覆盖记录 + 生效快照）。
    measure = FakeMeasure()
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": measure})
    output_dir = cli_env / "run-1"
    code = run_trial.main(_argv(cli_env, **{"--sample-count": "3"}))

    assert code == 0
    assert measure.captured_params[0].cold_start_sample_count == 3
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["param_overrides"] == {
        "coldStartSampleCount": {"value": 3, "source": "cli_override"}
    }
    assert header["params_snapshot"]["coldStartSampleCount"] == 3
    # 未覆盖的项保持配置值，覆盖记录里也不出现。
    assert header["params_snapshot"]["fileSyncRounds"] == DEFAULT_TRIAL_PARAMS.file_sync_rounds


def test_rounds_override_reaches_measure_and_header(cli_env, monkeypatch, capsys):
    measure = FakeFileSyncMeasure()
    monkeypatch.setattr(run_trial, "MEASURES", {"file_sync": measure})
    monkeypatch.setenv("AF_TRIAL_SANDBOX_TEMPLATE", "ho5f4638c8aps8eddk8a")
    output_dir = cli_env / "run-1"
    code = run_trial.main(_file_sync_argv(cli_env, **{"--rounds": "2"}))

    assert code == 0
    assert measure.captured_params[0].file_sync_rounds == 2
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["param_overrides"] == {"fileSyncRounds": {"value": 2, "source": "cli_override"}}
    assert header["params_snapshot"]["fileSyncRounds"] == 2


def test_no_override_leaves_param_overrides_empty(cli_env, monkeypatch, capsys):
    measure = FakeMeasure()
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": measure})
    output_dir = cli_env / "run-1"
    assert run_trial.main(_argv(cli_env)) == 0
    header = json.loads((output_dir / "header.json").read_text(encoding="utf-8"))
    assert header["param_overrides"] == {}
    assert header["params_snapshot"]["coldStartSampleCount"] == DEFAULT_TRIAL_PARAMS.cold_start_sample_count


class CrashingMidwayMeasure:
    """产出第 1 条并回调后、第 2 条产出前崩掉：模拟运行中途被异常打断。"""

    SCENARIO = "cold_start"

    def plan(self, params, *, image_ref=None, data_size_mib=None, concurrency=None):
        return types.SimpleNamespace(description="半途崩溃计划", groups=[], total_samples=2)

    def run(self, header, provider, params, plan, on_sample=None):
        extra = ColdStartExtra(
            case="warm_template_create",
            image_ref="registry/af:v1",
            image_size_gib=1.0,
            create_ms=1,
            ready_ms=1,
            sandbox_id="sbx-1",
        )
        on_sample(make_sample(header, 1, extra, duration_ms=1, success=True))
        raise RuntimeError("模拟运行中途被异常打断")


def test_samples_are_written_one_by_one_and_kept_when_run_crashes(cli_env, monkeypatch):
    # 样本逐条落盘：第 1 条写出后测量崩掉（非 TrialError → 退出码 3），
    # 已写的 header.json 与 samples.jsonl 的第 1 行原样保留，报告不出现——
    # 全部采集完再一次性写盘的话，这一条样本就丢了。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": CrashingMidwayMeasure()})
    output_dir = cli_env / "run-1"
    assert run_trial.main(_argv(cli_env)) == 3
    lines = (output_dir / "samples.jsonl").read_text(encoding="utf-8").splitlines()
    assert len(lines) == 1
    assert json.loads(lines[0])["sample_index"] == 1
    assert (output_dir / "header.json").exists()
    assert not (output_dir / "report.json").exists()


class NoCallbackMeasure(FakeMeasure):
    """返回样本却不回调 on_sample：测量实现漏了逐条落盘。"""

    def run(self, header, provider, params, plan, on_sample=None):
        return FakeMeasure.run(self, header, provider, params, plan, on_sample=None)


def test_measure_returning_samples_without_callback_is_rejected(cli_env, monkeypatch, capsys):
    # 返回 2 条却一条都没回调：落盘文件会缺样本，报告与原始记录对不上——
    # 当场拦下（退出码 2），报告不生成。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": NoCallbackMeasure()})
    output_dir = cli_env / "run-1"
    assert run_trial.main(_argv(cli_env)) == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "on_sample" in payload["error"]
    assert not (output_dir / "report.json").exists()


def test_non_cold_start_without_template_env_rejected_before_any_write(cli_env, monkeypatch, capsys):
    # 冷启动以外的场景没有 --image，模板只能来自环境变量；缺了就在写盘之前
    # 拦下（退出码 2、点名变量），否则每一轮创建都会失败、白产生一整轮失败样本。
    monkeypatch.setattr(run_trial, "MEASURES", {"file_sync": FakeFileSyncMeasure()})
    assert run_trial.main(_file_sync_argv(cli_env)) == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "AF_TRIAL_SANDBOX_TEMPLATE" in payload["error"]
    assert list(cli_env.iterdir()) == []  # 没有建目录、没有写任何文件


def test_file_sync_header_records_template_from_env(cli_env, monkeypatch):
    # file_sync 没有 --image：头部的 image 记环境变量 AF_TRIAL_SANDBOX_TEMPLATE
    # （提供方创建沙箱时也从它取模板），事后能对上"这次用的是哪个模板"。
    monkeypatch.setattr(run_trial, "MEASURES", {"file_sync": FakeFileSyncMeasure()})
    monkeypatch.setenv("AF_TRIAL_SANDBOX_TEMPLATE", "ho5f4638c8aps8eddk8a")
    assert run_trial.main(_file_sync_argv(cli_env)) == 0
    header = json.loads((cli_env / "run-1" / "header.json").read_text(encoding="utf-8"))
    assert header["image"] == "ho5f4638c8aps8eddk8a"
    # 冷启动的头部 image 仍是命令行 --image，不受该环境变量影响。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    assert run_trial.main(_argv(cli_env, out_name="run-2")) == 0
    header2 = json.loads((cli_env / "run-2" / "header.json").read_text(encoding="utf-8"))
    assert header2["image"] == "registry/af:v1"


def test_sample_count_zero_rejected_before_any_write(cli_env, capsys):
    # 0 不是合法的小样本数：在任何写盘之前拒绝，结果根目录保持为空。
    code = run_trial.main(_argv(cli_env, **{"--sample-count": "0"}))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--sample-count" in payload["error"]
    assert list(cli_env.iterdir()) == []


def test_sample_count_negative_rejected_before_any_write(cli_env, capsys):
    code = run_trial.main(_argv(cli_env, **{"--sample-count": "-3"}))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--sample-count" in payload["error"]
    assert list(cli_env.iterdir()) == []


def test_sample_count_non_integer_exits_via_argparse(cli_env):
    with pytest.raises(SystemExit) as exc_info:
        run_trial.main(_argv(cli_env, **{"--sample-count": "abc"}))
    assert exc_info.value.code == 2


def test_sample_count_on_wrong_scenario_rejected(cli_env, monkeypatch, capsys):
    # --sample-count 只配 cold_start 用，file_sync 带上它直接报错。
    monkeypatch.setattr(run_trial, "MEASURES", {"file_sync": FakeFileSyncMeasure()})
    code = run_trial.main(_file_sync_argv(cli_env, **{"--sample-count": "3"}))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--sample-count" in payload["error"]


def test_rounds_on_wrong_scenario_rejected(cli_env, capsys):
    # --rounds 只配 file_sync 用，cold_start 带上它直接报错。
    code = run_trial.main(_argv(cli_env, **{"--rounds": "2"}))
    assert code == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--rounds" in payload["error"]


def test_blank_image_on_cold_start_rejected_before_any_write(cli_env, monkeypatch, capsys):
    # --image 只有空白：等同于没给，必填检查不能被绕过（否则写出头部后要么
    # 建出整批失败样本、要么悄悄退回环境变量里的模板）。
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    argv = _argv(cli_env)
    argv[argv.index("--image") + 1] = "   "
    assert run_trial.main(argv) == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "--image" in payload["error"]
    assert list(cli_env.iterdir()) == []


def test_image_surrounding_whitespace_is_stripped_and_recorded(cli_env, monkeypatch):
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    argv = _argv(cli_env)
    argv[argv.index("--image") + 1] = "  ho5f4638c8aps8eddk8a \n"
    assert run_trial.main(argv) == 0
    header = json.loads((cli_env / "run-1" / "header.json").read_text(encoding="utf-8"))
    assert header["image"] == "ho5f4638c8aps8eddk8a"


def test_template_env_checked_before_config_load_and_probe(cli_env, monkeypatch, capsys):
    # 缺模板环境变量时不该先去读配置、探测接入点：两个都打桩成记录器，断言都没被调用。
    monkeypatch.setattr(run_trial, "MEASURES", {"file_sync": FakeFileSyncMeasure()})
    config_loads: list = []
    probes: list = []

    def fake_load():
        config_loads.append(1)
        return DEFAULT_TRIAL_PARAMS, []

    monkeypatch.setattr(run_trial, "load_trial_params", fake_load)
    monkeypatch.setattr(
        aliyun_agent_sandbox, "_probe_sandboxes", lambda api_url, api_key: probes.append(api_url) or 200
    )
    assert run_trial.main(_file_sync_argv(cli_env)) == 2
    payload = json.loads(capsys.readouterr().err.strip())
    assert "AF_TRIAL_SANDBOX_TEMPLATE" in payload["error"]
    assert config_loads == [] and probes == []
    assert list(cli_env.iterdir()) == []


def test_provider_gets_instance_ttl_for_reconnect(cli_env, monkeypatch):
    # 提供方拿到试验参数里的实例存活上限：重连（含恢复暂停实例）时原样传回
    # 开发包，否则开发包会把它重置成默认的 300 秒。
    captured: dict = {}
    real_get_provider = run_trial.providers_registry.get_provider

    def spy(name, **kwargs):
        captured.update(kwargs)
        return real_get_provider(name, **kwargs)

    monkeypatch.setattr(run_trial.providers_registry, "get_provider", spy)
    monkeypatch.setattr(run_trial, "MEASURES", {"cold_start": FakeMeasure()})
    assert run_trial.main(_argv(cli_env)) == 0
    assert captured["region"] == "cn-beijing"
    assert captured["default_timeout_seconds"] == DEFAULT_TRIAL_PARAMS.max_instance_ttl_seconds


class _FakeCommandExit(Exception):
    """e2b 2.31.0 对非零退出码抛出的异常形状（int 型 exit_code + stdout + stderr）。"""

    def __init__(self, stdout, stderr, exit_code, error=None):
        super().__init__(f"Command exited with code {exit_code}")
        self.stdout, self.stderr, self.exit_code, self.error = stdout, stderr, exit_code, error


def test_sensitive_text_in_sdk_errors_never_reaches_records(cli_env, monkeypatch, capsys):
    """带敏感字样的假错误走一遍真实命令行 + 真实冷启动测量 + 真实适配器（假开发包）。

    第 1 个样本：暂停调用抛出消息里带钥匙的异常；第 2 个样本：暂停成功、恢复后
    读标记文件的命令以非零退出码结束且 stderr 里带钥匙。写进 header / samples /
    report 与标准错误输出里的内容只能有 ***，不能有钥匙原文。
    """
    key = "cli-test-key-not-real"
    state = {"pauses": 0, "marker": None, "resumed": False}

    class FakeSbx:
        def __init__(self):
            self.sandbox_id = "sbx-leak"
            self.commands = self
            self.files = self

        def run(self, cmd, timeout=None, **kwargs):
            if cmd == "true":
                return types.SimpleNamespace(stdout="", stderr="", exit_code=0, error=None)
            if cmd.startswith("sh -c ") and "printf" in cmd:
                import re
                state["marker"] = re.search(r"[0-9a-f]{32}", cmd).group(0)  # 标记值是随机十六进制串
                return types.SimpleNamespace(stdout="", stderr="", exit_code=0, error=None)
            if cmd.startswith("cat "):
                if state["resumed"]:
                    # 恢复后标记文件读不回来：非零退出码，stderr 里带钥匙
                    raise _FakeCommandExit("", f"cat: permission denied, caller had {key}\n", 1)
                return types.SimpleNamespace(stdout=state["marker"] or "", stderr="", exit_code=0, error=None)
            return types.SimpleNamespace(stdout="", stderr="", exit_code=0, error=None)

        def pause(self, keep_memory=True, **kwargs):
            state["pauses"] += 1
            if state["pauses"] == 1:
                raise RuntimeError(f"pause rejected, request header X-API-Key: {key}")
            return True

        def get_info(self, **kwargs):
            return types.SimpleNamespace(sandbox_id=self.sandbox_id, template_id="t", state="running")

    class FakeSandbox:
        @classmethod
        def create(cls, template=None, timeout=None, lifecycle=None, **kwargs):
            state["resumed"] = False
            return FakeSbx()

        @classmethod
        def connect(cls, sandbox_id=None, timeout=None, **kwargs):
            state["resumed"] = True  # 重连即恢复
            return FakeSbx()

        @classmethod
        def kill(cls, sandbox_id=None, **kwargs):
            return True

    class FakeLifecycle(dict):
        pass

    fake_e2b = types.ModuleType("e2b")
    fake_e2b.Sandbox = FakeSandbox
    fake_pkg = types.ModuleType("e2b.sandbox")
    fake_api = types.ModuleType("e2b.sandbox.sandbox_api")
    fake_api.SandboxLifecycle = FakeLifecycle
    fake_pkg.sandbox_api = fake_api
    fake_e2b.sandbox = fake_pkg
    import sys
    monkeypatch.setitem(sys.modules, "e2b", fake_e2b)
    monkeypatch.setitem(sys.modules, "e2b.sandbox", fake_pkg)
    monkeypatch.setitem(sys.modules, "e2b.sandbox.sandbox_api", fake_api)
    from trials import measure_cold_start

    monkeypatch.setattr(measure_cold_start, "READYNESS_POLL_INTERVAL_SECONDS", 0)
    monkeypatch.setattr(measure_cold_start, "PAUSE_HOLD_SECONDS", 0)

    assert run_trial.main(_argv(cli_env, **{"--sample-count": "2"})) == 0
    output_dir = cli_env / "run-1"
    blob = "".join(
        (output_dir / name).read_text(encoding="utf-8")
        for name in ("header.json", "samples.jsonl", "report.json", "report.md")
    )
    captured = capsys.readouterr()
    assert key not in blob
    assert key not in captured.err and key not in captured.out
    samples = [json.loads(line) for line in (output_dir / "samples.jsonl").read_text(encoding="utf-8").splitlines()]
    pause_samples = [s for s in samples if s["extra"]["case"] == "pause_resume"]
    assert [s["error_type"] for s in pause_samples] == ["pause_failed", "resume_failed"]
    assert "***" in pause_samples[0]["error_message"]  # 暂停失败：钥匙替换成星号
    assert pause_samples[1]["extra"]["file_survived"] is False  # 恢复后读标记失败：记未保留
    assert "读取标记文件失败" in pause_samples[1]["error_message"]
