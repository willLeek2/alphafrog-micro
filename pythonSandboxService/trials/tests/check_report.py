"""报告与判定器（trials.report）的行为检查：合成样本驱动，不依赖真实环境。"""

import json

import pytest

from trials.errors import TrialError
from trials.raw_record import (
    ColdStartExtra,
    ConcurrencyExtra,
    EgressExtra,
    FailureRecoveryExtra,
    FileSyncExtra,
    RunHeader,
    make_sample,
)
from trials.report import (
    build_report,
    evaluate_cold_start,
    evaluate_cost,
    evaluate_concurrency,
    evaluate_egress,
    evaluate_failure_recovery,
    evaluate_file_sync,
    report_to_dict,
    report_to_markdown,
    write_report,
)


def _header(scenario: str) -> RunHeader:
    return RunHeader(
        run_id="20261220T000000Z-abcdef",
        scenario=scenario,
        provider="aliyun_agent_sandbox",
        region="cn-hangzhou",
        image=None,
        operator="tester",
        started_at="2026-12-20T00:00:00Z",
        params_snapshot={"source": "defaults"},
        results_root="/var/tmp/alphafrog-sandbox-trials/results",
    )


def _cold(header, index, case, size_gib, duration_ms, success=True):
    extra = ColdStartExtra(
        case=case,
        image_ref="registry/af:v1",
        image_size_gib=size_gib,
        create_ms=duration_ms,
        ready_ms=duration_ms,
        sandbox_id=f"sbx-{index}",
    )
    return make_sample(header, index, extra, duration_ms=duration_ms, success=success)


def _fs(header, index, direction, size_mib, mode, duration_ms, sha=None, round_index=1, success=True):
    access_mode = "read_only" if direction == "download" else "write_only"
    extra = FileSyncExtra(
        direction=direction,
        size_mib=size_mib,
        size_bytes=size_mib * 1024 * 1024,
        transfer_mode=mode,
        access_mode=access_mode,
        started_at=None,
        finished_at=None,
        sha256=sha,
        round_index=round_index,
    )
    return make_sample(header, index, extra, duration_ms=duration_ms, success=success)


def _egress(header, index, target, in_whitelist, reachable, blocked, bypass="none"):
    extra = EgressExtra(
        target=target,
        in_whitelist=in_whitelist,
        reachable=reachable,
        blocked=blocked,
        bypass_attempt=bypass,
    )
    return make_sample(header, index, extra, duration_ms=100, success=True)


def _recovery(header, index, kind, recovered, consistent, duration_ms, overwrote=False):
    extra = FailureRecoveryExtra(
        scenario_kind=kind,
        kill_at=None,
        artifact_name="artifact.bin",
        sha256_before="aa",
        sha256_after="aa" if consistent else "bb",
        recovered=recovered,
        consistent=consistent,
        incomplete_file_overwrote=overwrote,
    )
    return make_sample(header, index, extra, duration_ms=duration_ms, success=recovered)


def _concurrency(header, index, requested, succeeded, duration_ms):
    extra = ConcurrencyExtra(
        requested=requested,
        succeeded=succeeded,
        failed=requested - succeeded,
        quota_error_code=None,
        peak_created=succeeded,
    )
    return make_sample(header, index, extra, duration_ms=duration_ms, success=True)


# --------------------------------------------------------------------------
# 冷启动判定
# --------------------------------------------------------------------------


def test_cold_start_evaluator_pass_on_good_latencies():
    header = _header("cold_start")
    samples = []
    index = 1
    cases = [
        ("warm_template_create", 1.0, [900 + i for i in range(20)]),    # p95=918 ≤ 1500
        ("pause_resume", 1.0, [700 + i for i in range(20)]),            # p95=718 ≤ 1000
        ("cold_create_no_cache", 1.0, [10000 + i for i in range(20)]),  # p95 ≤ 15000，1GiB 档
        ("cold_create_no_cache", 3.0, [12000 + i for i in range(20)]),  # p95 ≤ 15000，3GiB 档
    ]
    for case, size_gib, durations in cases:
        for duration in durations:
            samples.append(_cold(header, index, case, size_gib, duration))
            index += 1

    verdicts = evaluate_cold_start(None, samples)
    assert len(verdicts) == 3
    assert all(verdict.passed is True for verdict in verdicts)


def test_cold_start_evaluator_fail_quotes_measured_and_threshold():
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "warm_template_create", 1.0, 6200) for i in range(20)]
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[0].passed is False
    # blocking_reason 必须引用实测值与阈值，不能只说"不达标"。
    assert "6200" in verdicts[0].blocking_reason
    assert "1500" in verdicts[0].blocking_reason
    assert verdicts[0].retest_conditions


def test_cold_start_evaluator_no_cache_success_rate_fail():
    header = _header("cold_start")
    samples = []
    for i in range(20):
        success = i != 0  # 20 个里 1 个失败 → 成功率 95%，低于 99%
        samples.append(_cold(header, i + 1, "cold_create_no_cache", 1.0, 11000, success=success))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is False
    assert "成功率" in verdicts[2].blocking_reason
    assert "95" in verdicts[2].blocking_reason


# --------------------------------------------------------------------------
# 文件同步判定
# --------------------------------------------------------------------------


def test_file_sync_evaluator_pass_with_roundtrip_pairs():
    header = _header("file_sync")
    samples = []
    index = 1
    for i in range(10):  # 1 MiB：耗时 ≤ 500 毫秒，成功率 100%
        samples.append(_fs(header, index, "upload", 1, "native_api", 400 + i)); index += 1
    for round_index in range(1, 6):  # 50 MiB：上传/下载 sha 一致，耗时 ≤ 5000 毫秒
        for direction, mode in (("upload", "native_api"), ("download", "native_api"),
                                ("upload", "presigned_url"), ("download", "presigned_url")):
            samples.append(_fs(header, index, direction, 50, mode, 4000 + index,
                               sha=f"sha-{round_index}", round_index=round_index))
            index += 1

    verdicts = evaluate_file_sync(None, samples)
    assert len(verdicts) == 2
    assert all(verdict.passed is True for verdict in verdicts)


def test_file_sync_evaluator_fail_on_slow_1mib():
    header = _header("file_sync")
    samples = [_fs(header, i + 1, "upload", 1, "native_api", 800) for i in range(10)]
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[0].passed is False
    assert "800" in verdicts[0].blocking_reason
    assert "500" in verdicts[0].blocking_reason


def test_file_sync_evaluator_fail_on_roundtrip_mismatch():
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        samples.append(_fs(header, index, "upload", 50, "native_api", 4000,
                           sha="aa", round_index=round_index))
        index += 1
        # 下载回来的 sha 与上传不一致 → 往返校验一致率 0%
        samples.append(_fs(header, index, "download", 50, "native_api", 4200,
                           sha="bb", round_index=round_index))
        index += 1
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is False
    assert "往返校验一致率" in verdicts[1].blocking_reason


# --------------------------------------------------------------------------
# 出口策略判定
# --------------------------------------------------------------------------


def test_egress_evaluator_pass_when_whitelist_open_and_bypass_blocked():
    header = _header("egress")
    samples = []
    index = 1
    for i in range(5):
        samples.append(_egress(header, index, "行情接口域名", True, True, False)); index += 1
    for target, bypass in (("名单外域名", "none"), ("名单外域名2", "none"),
                           ("203.0.113.9", "direct_ip"), ("evil.example", "dns_override")):
        samples.append(_egress(header, index, target, False, False, True, bypass)); index += 1

    verdicts = evaluate_egress(None, samples)
    assert verdicts[0].passed is True
    assert verdicts[1].passed is True


def test_egress_evaluator_fail_on_unreachable_and_leak():
    header = _header("egress")
    samples = []
    index = 1
    for i in range(4):
        samples.append(_egress(header, index, "行情接口域名", True, True, False)); index += 1
    # 白名单里有一个不可达 → 可达率 80%
    samples.append(_egress(header, index, "行情接口域名2", True, False, False)); index += 1
    for i in range(4):
        samples.append(_egress(header, index, "名单外域名", False, False, True)); index += 1
    # 一次直连数字 IP 没被拦 → 拦截率 80%
    samples.append(_egress(header, index, "203.0.113.9", False, True, False, "direct_ip")); index += 1

    verdicts = evaluate_egress(None, samples)
    assert verdicts[0].passed is False
    assert "80" in verdicts[0].blocking_reason
    assert verdicts[1].passed is False
    assert "203.0.113.9" in verdicts[1].blocking_reason


# --------------------------------------------------------------------------
# 失败恢复 / 成本 / 并发判定（补充覆盖）
# --------------------------------------------------------------------------


def test_failure_recovery_evaluator_pass():
    header = _header("failure_recovery")
    # 对照组不入判定
    control = [_recovery(header, 1, "ephemeral_kill_control", False, False, 100)]
    samples = control + [
        _recovery(header, i + 10, "persistent_kill_recovery", True, True, 3000 + i)
        for i in range(10)
    ]
    verdicts = evaluate_failure_recovery(None, samples)
    assert verdicts[0].passed is True


def test_failure_recovery_evaluator_fail_on_overwrite():
    header = _header("failure_recovery")
    samples = [
        _recovery(header, i + 1, "persistent_kill_recovery", True, True, 3000)
        for i in range(9)
    ]
    samples.append(_recovery(header, 100, "persistent_kill_recovery", True, True, 3000, overwrote=True))
    verdicts = evaluate_failure_recovery(None, samples)
    assert verdicts[0].passed is False
    assert "临时文件" in verdicts[0].blocking_reason


def test_cost_evaluator_defers_until_real_bill_imported():
    verdicts = evaluate_cost(None, [])
    assert len(verdicts) == 3
    for verdict in verdicts:
        assert verdict.passed is None
        assert "真实账单" in verdict.blocking_reason


def test_concurrency_evaluator_pass_and_fail():
    header = _header("concurrency")
    good = [_concurrency(header, 1, 50, 50, 4200)]
    verdicts = evaluate_concurrency(None, good)
    assert verdicts[0].passed is True

    bad = [_concurrency(header, 1, 50, 45, 4200)]  # 45/50 = 90% < 99%
    verdicts = evaluate_concurrency(None, bad)
    assert verdicts[0].passed is False
    assert "90" in verdicts[0].blocking_reason


# --------------------------------------------------------------------------
# build_report 与输出
# --------------------------------------------------------------------------


def test_build_report_with_zero_samples_marks_all_unverifiable():
    header = _header("cold_start")
    report = build_report(header, [])
    assert len(report.measurements) == 1
    measurement = report.measurements[0]
    assert measurement.scenario == "cold_start"
    assert measurement.sample_count == 0
    assert measurement.success_rate is None
    assert measurement.p50_ms is None
    assert measurement.p95_ms is None
    for result in measurement.acceptance_results:
        assert result["passed"] is None
        assert result["blocking_reason"] == "无样本"
    assert report.conclusion.overall == "受阻"
    assert report.test_data["sensitive"] is False
    assert len(report.cross_cutting_checks) == 4


def test_production_cutover_recommended_is_always_false():
    header = _header("egress")
    samples = []
    index = 1
    for i in range(5):
        samples.append(_egress(header, index, "行情接口域名", True, True, False)); index += 1
    for i in range(5):
        samples.append(_egress(header, index, "203.0.113.9", False, False, True, "direct_ip")); index += 1
    report = build_report(header, samples)
    # 即便该场景全部达标，报告也无权建议切换生产流量。
    assert report.conclusion.production_cutover_recommended is False
    assert report_to_dict(report)["conclusion"]["production_cutover_recommended"] is False


def test_markdown_contains_verdict_words_and_conclusion():
    header = _header("cold_start")
    report = build_report(header, [])  # 无样本：三态里"无法判定"必然出现
    markdown = report_to_markdown(report)
    assert "达标" in markdown
    assert "不达标" in markdown
    assert "无法判定" in markdown
    assert report.conclusion.overall in markdown
    assert "生产切换" in markdown


def test_write_report_produces_json_and_markdown(tmp_path):
    header = _header("file_sync")
    samples = [_fs(header, i + 1, "upload", 1, "native_api", 400 + i) for i in range(10)]
    report = build_report(header, samples)
    output_dir = tmp_path / "run-1"
    write_report(report, output_dir)
    report_json = json.loads((output_dir / "report.json").read_text(encoding="utf-8"))
    assert report_json["report_version"] == "0.1.0"
    assert report_json["conclusion"]["overall"] == report.conclusion.overall
    assert len(report_json["measurements"]) == 1
    markdown = (output_dir / "report.md").read_text(encoding="utf-8")
    assert "# 沙箱替换试验报告" in markdown
