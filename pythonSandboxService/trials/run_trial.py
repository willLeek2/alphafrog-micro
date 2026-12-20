"""试验命令行入口：``python -m trials``（工作目录需在 pythonSandboxService/）。

执行顺序刻意安排成"先守卫、后写盘"：

1. 解析命令行参数（必填项、取值范围由 argparse 拦）；
2. 跨字段规则校验（哪些选项只配哪些场景用）；
3. --confirm-trial-only 确认标记；
4. 反向守卫：任何环境变量带生产标识（AF_ENV/APP_ENV/… 含 prod）就拒绝；
5. "沙箱必须直连"的代理检查；
6. 输出目录守卫（必须在 AF_TRIAL_RESULTS_ROOT 内、不在代码仓库里、非空即拒绝）；
7. 读试验参数（内置默认值或 Nacos 一次只读拉取）；配置里的未知键警告会写进
   运行头部，并在标准错误输出一行 {"warnings": [...]}（无警告时不输出）；
8. 取提供方并做试验环境校验；
9. 以上全部通过后才建目录、写 header.json，然后跑测量、逐条落盘样本、
   生成报告、打印一行汇总 JSON。

退出码约定：0 成功；2 试验流程内的可预期错误（参数、守卫、配置、提供方），
stderr 输出一行 {"error": "..."}——这类错误在建目录之前抛出时不写任何文件，
只有在测量阶段（header.json 已写、样本逐条落盘时）抛出才会留下已写的部分；
3 其他异常（含测量桩的"待试验环境"占位），stderr 输出一行
{"error": ..., "error_type": ...}（消息经 safe_error 脱敏），已写入的
header.json 与 samples.jsonl 原样保留，供事后核对。
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import socket
import sys
from datetime import datetime, timezone
from pathlib import Path

from trials.errors import TrialError
from trials.measures_registry import MEASURES
from trials.providers import registry as providers_registry
from trials.raw_record import (
    RunHeader,
    append_jsonl,
    make_sample,
    safe_error,
    utc_now_iso,
)
from trials.report import build_report, write_report
from trials.trial_env import (
    assert_not_production_environment,
    assert_sandbox_reached_directly,
    assert_trial_only,
    resolve_output_dir,
)
from trials.trial_params import load_trial_params

HEADER_FILENAME = "header.json"
SAMPLES_FILENAME = "samples.jsonl"
REPORT_JSON_FILENAME = "report.json"


def _build_parser() -> argparse.ArgumentParser:
    """命令行参数定义。必填项与取值范围在这里拦，跨字段关系在 main 里拦。"""
    parser = argparse.ArgumentParser(
        prog="python -m trials",
        description="沙箱替换试验：六项测量（骨架阶段只有采样计划与占位实现）",
    )
    parser.add_argument(
        "--provider",
        required=True,
        choices=sorted(providers_registry.PROVIDERS),
        help="沙箱提供方（当前仅 aliyun_agent_sandbox）",
    )
    from trials.acceptance import SCENARIOS

    parser.add_argument(
        "--scenario",
        required=True,
        choices=list(SCENARIOS),
        help="试验场景：cold_start/cost/file_sync/failure_recovery/egress/concurrency",
    )
    parser.add_argument(
        "--output-dir",
        required=True,
        help="本次运行的输出目录（必须在 AF_TRIAL_RESULTS_ROOT 内、仓库之外）",
    )
    parser.add_argument("--region", required=True, help="沙箱地域（试验定在北京，如 cn-beijing）")
    parser.add_argument(
        "--image",
        default=None,
        help="自定义镜像引用（仅 cold_start 允许且必填，其他场景禁止）",
    )
    parser.add_argument(
        "--data-size-mib",
        type=int,
        default=None,
        choices=[1, 50],
        help="文件同步样本体积（仅 file_sync 允许且必填，其他场景禁止）",
    )
    parser.add_argument(
        "--concurrency",
        type=int,
        default=None,
        choices=[50, 100],
        help="并发档位（仅 concurrency 允许且必填，其他场景禁止）",
    )
    parser.add_argument(
        "--confirm-trial-only",
        action="store_true",
        help="确认本次操作只针对试验环境（不带此标记一律拒绝执行）",
    )
    return parser


def _validate_scenario_options(args: argparse.Namespace) -> None:
    """跨字段规则：三个选项各自只配一个场景用，且该场景必填。

    这些规则不放进 argparse（argparse 只做单参数校验），因为它们是选项之间
    的关系；在这里抛 TrialError 才能保证 stderr 输出统一的 {"error": ...}。
    """
    if args.scenario == "cold_start":
        if not args.image:
            raise TrialError("场景 cold_start 必须提供 --image（自定义镜像引用）")
    elif args.image is not None:
        raise TrialError(f"场景 {args.scenario} 不允许提供 --image（仅 cold_start 需要）")

    if args.scenario == "file_sync":
        if args.data_size_mib is None:
            raise TrialError("场景 file_sync 必须提供 --data-size-mib（1 或 50）")
    elif args.data_size_mib is not None:
        raise TrialError(f"场景 {args.scenario} 不允许提供 --data-size-mib（仅 file_sync 需要）")

    if args.scenario == "concurrency":
        if args.concurrency is None:
            raise TrialError("场景 concurrency 必须提供 --concurrency（50 或 100）")
    elif args.concurrency is not None:
        raise TrialError(f"场景 {args.scenario} 不允许提供 --concurrency（仅 concurrency 需要）")


def _new_run_id() -> str:
    """运行标识：UTC 时间戳（YYYYMMDDTHHMMSSZ）+ 6 位随机十六进制。"""
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    return f"{stamp}-{secrets.token_hex(3)}"


def _emit_stderr(payload: dict) -> None:
    """stderr 输出一行 JSON（错误信息已经过脱敏，不含密钥与内网地址）。"""
    print(json.dumps(payload, ensure_ascii=False), file=sys.stderr)


def main(argv: list[str] | None = None) -> int:
    """试验命令行主流程，返回进程退出码（0/2/3，含义见模块 docstring）。"""
    parser = _build_parser()
    args = parser.parse_args(argv)

    output_dir: Path | None = None
    try:
        _validate_scenario_options(args)
        assert_trial_only(args.confirm_trial_only)
        # 反向守卫也在写盘之前：生产机上的任何环境标识都会被拒，试验脚本
        # 绝不能在生产机上执行。
        assert_not_production_environment()
        # 代理检查也在写盘之前：走代理会被钥匙的来源地址允许名单拒绝，没必要先建目录。
        assert_sandbox_reached_directly()
        # 守卫必须在任何写盘动作之前：resolve_output_dir 只校验不创建。
        output_dir = resolve_output_dir(args.output_dir)
        params, param_warnings = load_trial_params()
        # 参数警告不能只打在屏幕上就丢：写一行到 stderr（无警告时不输出），
        # 并随运行头部落盘，事后才能说清"这次运行忽略了哪些配置项"。
        if param_warnings:
            _emit_stderr({"warnings": param_warnings})
        provider = providers_registry.get_provider(args.provider)
        provider.assert_trial_environment()

        # 执行人来自环境变量 AF_TRIAL_OPERATOR（试验操作者的标识），刻意不设
        # 命令行选项，避免脚本里硬编码人名。
        operator = os.environ.get("AF_TRIAL_OPERATOR", "").strip() or "unknown"
        # 运行机所在地域来自环境变量 AF_TRIAL_RUNNER_REGION（如 cn-beijing），
        # 未声明记 unknown；主机名取本机 socket.gethostname()。两者都进运行
        # 头部与报告，供解读耗时类数据时判断运行机与沙箱是否同在一个地域。
        runner_region = os.environ.get("AF_TRIAL_RUNNER_REGION", "").strip() or "unknown"

        header = RunHeader(
            run_id=_new_run_id(),
            scenario=args.scenario,
            provider=args.provider,
            region=args.region,
            image=args.image,
            operator=operator,
            environment="trial",
            started_at=utc_now_iso(),
            params_snapshot=params.to_snapshot_dict(),
            results_root=os.environ.get("AF_TRIAL_RESULTS_ROOT", ""),
            param_warnings=param_warnings,
            runner_region=runner_region,
            runner_host=socket.gethostname(),
        )

        output_dir.mkdir(parents=True, exist_ok=True)
        header_path = output_dir / HEADER_FILENAME
        header_path.write_text(
            json.dumps(header.to_dict(), ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

        measure = MEASURES[args.scenario]
        sample_plan = measure.plan(
            params,
            image_ref=args.image,
            data_size_mib=args.data_size_mib,
            concurrency=args.concurrency,
        )
        samples = measure.run(header, provider, params, sample_plan)

        samples_path = output_dir / SAMPLES_FILENAME
        for index, sample in enumerate(samples, start=1):
            if sample.sample_index != index:
                # 序号必须连续：序号错位说明测量代码组装错了，当场拦截。
                raise TrialError(
                    f"样本序号不连续：期望 {index}，实际 {sample.sample_index}"
                )
            append_jsonl(samples_path, sample.to_dict())

        report = build_report(header, samples)
        write_report(report, output_dir)

        summary_line = {
            "run_id": header.run_id,
            "scenario": header.scenario,
            "success_count": report.measurements[0].success_count,
            "failure_count": report.measurements[0].failure_count,
            "raw_record_path": str(samples_path),
            "report_path": str(output_dir / REPORT_JSON_FILENAME),
        }
        print(json.dumps(summary_line, ensure_ascii=False))
        return 0
    except TrialError as exc:
        # 可预期错误：统一一行 {"error": ...}，退出码 2。
        _emit_stderr({"error": str(exc)})
        return 2
    except Exception as exc:  # noqa: BLE001
        # 未知异常（含测量桩的 NotImplementedError）：脱敏后输出类型与占位消息，
        # 退出码 3；已写入的样本文件原样保留。
        error_type, error_message = safe_error(exc)
        _emit_stderr({"error": error_message, "error_type": error_type})
        return 3
