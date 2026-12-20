"""命令行主流程（trials.run_trial）的端到端检查。

方式：进程内调用 run_trial.main(argv)，用 monkeypatch 替换测量注册表里的
真实测量桩（注入返回 2 条样本的假测量），提供方用真实的占位实现（只做
试验环境标记校验，不做任何真实操作）。
"""

import json
import types

import pytest

from trials import run_trial
from trials.raw_record import ColdStartExtra, make_sample
from trials.trial_params import DEFAULT_TRIAL_PARAMS


class FakeMeasure:
    """假测量模块：plan 可执行，run 返回 2 条合成样本。"""

    SCENARIO = "cold_start"

    def plan(self, params, *, image_ref=None, data_size_mib=None, concurrency=None):
        return types.SimpleNamespace(description="假采样计划", groups=[], total_samples=2)

    def run(self, header, provider, params, plan):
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
            samples.append(make_sample(header, index, extra, duration_ms=950 + index, success=True))
        return samples


@pytest.fixture
def cli_env(monkeypatch, tmp_path):
    results_root = tmp_path / "results"
    results_root.mkdir()
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "trial")
    monkeypatch.setenv("AF_TRIAL_OPERATOR", "tester")
    monkeypatch.delenv("AF_TRIAL_NACOS_ADDRESS", raising=False)
    monkeypatch.delenv("AF_TRIAL_RUNNER_REGION", raising=False)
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


def test_real_stub_measure_exit_3_keeps_partial_records(cli_env, capsys):
    # 不注入假测量：真实测量桩全部是"待试验环境"占位，必然抛 NotImplementedError。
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
    # NO_PROXY 覆盖沙箱域名时代理设置不再拦截，流程走到测量桩（占位抛 NotImplementedError → 退出码 3）。
    monkeypatch.setenv("https_proxy", "http://127.0.0.1:7890")
    monkeypatch.setenv("NO_PROXY", "localhost,.sandbox.aliyuncs.com")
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
