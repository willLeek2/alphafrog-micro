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


def _fs(header, index, direction, size_mib, mode, duration_ms, sha=None, round_index=1, success=True, error_type=None):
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
    return make_sample(header, index, extra, duration_ms=duration_ms, success=success, error_type=error_type)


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
    index = 1
    for i in range(20):
        success = i != 0  # 1GiB 档 20 个里 1 个失败 → 成功率 95%，低于 99%
        samples.append(_cold(header, index, "cold_create_no_cache", 1.0, 11000, success=success))
        index += 1
    # 验收线覆盖两档：3GiB 档全部成功且耗时达标，让它不干扰这次失败判定。
    for i in range(20):
        samples.append(_cold(header, index, "cold_create_no_cache", 3.0, 12000))
        index += 1
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is False
    assert "成功率" in verdicts[2].blocking_reason
    assert "95" in verdicts[2].blocking_reason


def test_cold_start_evaluator_counts_failures_into_p95():
    # 30 个样本 29 次失败、只有 1 次成功：只拿成功样本算 p95 会"1 次也达标"。
    # 失败按无穷大耗时计入后，第 95 百分位的名次落在失败样本上 → 不达标。
    header = _header("cold_start")
    samples = []
    for i in range(29):
        samples.append(_cold(header, i + 1, "warm_template_create", 1.0, None, success=False))
    samples.append(_cold(header, 30, "warm_template_create", 1.0, 500))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[0].passed is False
    # 原因要写明总数与失败数，让人一眼看出是"失败太多"而不是"太慢"。
    assert "共 30 次" in verdicts[0].blocking_reason
    assert "失败 29 次" in verdicts[0].blocking_reason


def test_cold_start_evaluator_single_failure_does_not_break_p95():
    # 30 个样本只有 1 次失败：第 95 百分位（第 29 名）落在成功样本上，
    # 耗时又达标 → 通过。单次失败不该把整条线判死。
    header = _header("cold_start")
    samples = []
    for i in range(29):
        samples.append(_cold(header, i + 1, "pause_resume", 1.0, 700 + i))
    samples.append(_cold(header, 30, "pause_resume", 1.0, None, success=False))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[1].passed is True


def test_cold_start_evaluator_no_cache_missing_bucket_unverifiable():
    # 无缓存首次新建只有 1 GiB 档样本：缺 3 GiB 档不能下结论，判"无法判定"
    # 并写明缺哪一档（旧行为是只拿 1 GiB 档下结论）。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "cold_create_no_cache", 1.0, 11000) for i in range(20)]
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is None
    assert "3GiB" in verdicts[2].blocking_reason
    assert "缺少" in verdicts[2].blocking_reason


def test_cold_start_evaluator_no_cache_missing_durations_unverifiable():
    # 两档样本都在，但 3GiB 档没有成功样本耗时：跳过比较会伪装成达标，
    # 必须判"无法判定"并指出是哪一档缺耗时。
    header = _header("cold_start")
    samples = []
    index = 1
    for i in range(10):
        samples.append(_cold(header, index, "cold_create_no_cache", 1.0, 11000))
        index += 1
    for i in range(10):
        samples.append(_cold(header, index, "cold_create_no_cache", 3.0, None))
        index += 1
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is None
    assert "3GiB" in verdicts[2].blocking_reason
    assert "缺少有效耗时" in verdicts[2].blocking_reason


def test_cold_start_success_without_duration_is_unverifiable():
    # 29 条正常成功 + 1 条成功但缺耗时、0 条失败：第 95 百分位的名次落在成功样本上，
    # 但成功样本里有缺耗时的，分位算不完整——不能当达标，也不是"落在失败样本上"。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "warm_template_create", 1.0, 900 + i) for i in range(29)]
    samples.append(_cold(header, 30, "warm_template_create", 1.0, None))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[0].passed is None
    assert "1 条成功样本缺少有效耗时" in verdicts[0].blocking_reason
    assert "失败样本上" not in verdicts[0].blocking_reason


def test_cold_start_missing_duration_with_single_failure_is_unverifiable():
    # 28 条正常成功 + 1 条成功但缺耗时 + 1 条失败：失败数 1 不超过 30 − 29，
    # 名次落在成功样本上；缺耗时的成功样本让分位算不出来 → 无法判定，
    # 不能张冠李戴说成"第 95 百分位落在失败样本上"。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "pause_resume", 1.0, 700 + i) for i in range(28)]
    samples.append(_cold(header, 29, "pause_resume", 1.0, None))
    samples.append(_cold(header, 30, "pause_resume", 1.0, None, success=False))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[1].passed is None
    assert "缺少有效耗时" in verdicts[1].blocking_reason
    assert "失败样本上" not in verdicts[1].blocking_reason


def test_cold_start_two_failures_out_of_thirty_fail():
    # 30 个样本 2 次失败：失败数 2 > 30 − ⌈0.95×30⌉ = 1，第 95 百分位必然落在
    # 失败样本上 → 不达标，直接按失败数判，不看耗时。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "warm_template_create", 1.0, 500) for i in range(28)]
    samples.append(_cold(header, 29, "warm_template_create", 1.0, None, success=False))
    samples.append(_cold(header, 30, "warm_template_create", 1.0, None, success=False))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[0].passed is False
    assert "失败 2 次" in verdicts[0].blocking_reason


def test_cold_start_slow_sample_with_single_failure_reads_overall_rank():
    # 28 次 1000 毫秒 + 1 次 2000 毫秒（超标）+ 1 次失败：总体升序序列的第 29 名
    # （⌈0.95×30⌉）就是那次超标——失败按无穷大排在末尾。必须在成功耗时列表里
    # 按总体名次读下标 28；若在 29 条成功样本上重新折算（⌈0.95×29⌉ = 28）就会
    # 读到第 28 名的 1000 毫秒，把不达标误判成达标。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "warm_template_create", 1.0, 1000) for i in range(28)]
    samples.append(_cold(header, 29, "warm_template_create", 1.0, 2000))
    samples.append(_cold(header, 30, "warm_template_create", 1.0, None, success=False))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[0].passed is False
    assert "2000" in verdicts[0].blocking_reason
    # 走的是"实测值高于阈值"这条，不是"落在失败样本上"那条。
    assert "失败样本上" not in verdicts[0].blocking_reason


def test_cold_start_single_failure_with_fast_samples_still_passes():
    # 对照：29 次 900 毫秒 + 1 次失败，总体第 29 名是成功样本里的最后一条
    # （900 毫秒），低于阈值 1000 毫秒 → 达标。按总体名次读取不能把这种
    # 情况误判成不达标。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "pause_resume", 1.0, 900) for i in range(29)]
    samples.append(_cold(header, 30, "pause_resume", 1.0, None, success=False))
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[1].passed is True


def test_cold_start_no_cache_bucket_all_failed_is_fail_not_unverifiable():
    # 3GiB 档 10 次全部失败（成功率 0%）：没有任何成功耗时，若先查"有没有成功
    # 耗时"就会把明确的不达标说成无法判定；现在先查成功率 → 不达标。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "cold_create_no_cache", 1.0, 11000) for i in range(10)]
    samples += [
        _cold(header, 11 + i, "cold_create_no_cache", 3.0, None, success=False)
        for i in range(10)
    ]
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is False
    assert "3GiB 档实测成功率 0.0%" in verdicts[2].blocking_reason


def test_cold_start_no_cache_success_with_missing_duration_unverifiable():
    # 两档成功率都达标，但 1GiB 档有成功样本缺耗时：不能丢掉它算分位 → 无法判定。
    header = _header("cold_start")
    samples = [_cold(header, i + 1, "cold_create_no_cache", 1.0, 11000) for i in range(9)]
    samples.append(_cold(header, 10, "cold_create_no_cache", 1.0, None))
    samples += [_cold(header, 10 + i, "cold_create_no_cache", 3.0, 12000) for i in range(1, 11)]
    verdicts = evaluate_cold_start(None, samples)
    assert verdicts[2].passed is None
    assert "1GiB 档有 1 条成功样本缺少有效耗时" in verdicts[2].blocking_reason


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
    # 往返校验不一致要判不达标。50 兆字节档的判定通道是签名链接（可行通道），
    # 所以这里用 presigned_url 构造不一致的往返。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4000,
                           sha="aa", round_index=round_index))
        index += 1
        # 下载回来的 sha 与上传不一致 → 往返校验一致率 0%
        samples.append(_fs(header, index, "download", 50, "presigned_url", 4200,
                           sha="bb", round_index=round_index))
        index += 1
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is False
    assert "往返校验一致率" in verdicts[1].blocking_reason


def test_file_sync_50mib_judged_on_viable_channel_only():
    # 50 兆字节档：原生接口全部失败（单次传输体积上限），签名链接通道全部成功
    # 且耗时达标。旧逻辑把两条通道混算，总成功率 50%，会误判不达标；新逻辑
    # 只按可行通道（presigned_url）判定 → 通过，并在说明文字里写明排除原因。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        for direction in ("upload", "download"):
            # 原生接口在 50 兆字节档因单次传输体积上限全部失败（带错误类型）。
            samples.append(_fs(header, index, direction, 50, "native_api", None,
                               sha=None, round_index=round_index, success=False,
                               error_type="PayloadTooLarge"))
            index += 1
    for round_index in range(1, 6):
        for direction in ("upload", "download"):
            samples.append(_fs(header, index, direction, 50, "presigned_url", 4000 + index,
                               sha=f"sha-{round_index}", round_index=round_index))
            index += 1

    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is True
    # 说明文字写样本数、成功数与实际的失败类型分布，不预设失败原因。
    assert "原生接口 10 条样本" in verdicts[1].blocking_reason
    assert "成功 0 条" in verdicts[1].blocking_reason
    assert "PayloadTooLarge 10 条" in verdicts[1].blocking_reason
    assert "不计入判定" in verdicts[1].blocking_reason
    assert "见附加汇总" in verdicts[1].blocking_reason

    # 被排除通道的样本数、成功数、失败数、错误类型分布要如实留在附加汇总里。
    report = build_report(header, samples)
    per_mode = report.measurements[0].extra_summary["per_size_mode"]
    native_summary = per_mode["50MiB/native_api"]
    assert native_summary["sample_count"] == 10
    assert native_summary["success_count"] == 0
    assert native_summary["failure_count"] == 10
    assert native_summary["error_type_counts"] == {"PayloadTooLarge": 10}


def test_file_sync_50mib_roundtrip_pairs_per_transfer_mode():
    # 两条通道的轮次序号都从 1 开始：同一轮次序号在两条通道各有不同的 sha256
    # 时，必须按（通道, 轮次）分别配对、互不覆盖。旧逻辑只用 round_index 当键，
    # 且对全部 50 兆字节样本一起配对——同一轮里后写入的通道会覆盖先写入通道
    # 的 upload/download 值。
    # 构造：签名链接（可行通道）3 轮往返一致；原生接口（被排除通道）3 轮往返
    # 不一致；样本按"签名链接上传、原生上传、签名链接下载、原生下载"交错排列，
    # 让原生接口的记录恰好排在签名链接之后。若配对被覆盖，可行通道的往返
    # 会被原生接口的不一致 sha 污染而误判不达标；按通道配对则判定通过。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 4):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4200,
                           sha=f"presigned-{round_index}", round_index=round_index))
        index += 1
        samples.append(_fs(header, index, "upload", 50, "native_api", 4000,
                           sha=f"native-up-{round_index}", round_index=round_index))
        index += 1
        samples.append(_fs(header, index, "download", 50, "presigned_url", 4300,
                           sha=f"presigned-{round_index}", round_index=round_index))
        index += 1
        samples.append(_fs(header, index, "download", 50, "native_api", 4100,
                           sha=f"native-DOWN-{round_index}", round_index=round_index))
        index += 1

    verdicts = evaluate_file_sync(None, samples)
    # 可行通道（签名链接）的 3 轮全部一致 → 判定通过；被排除通道的不一致
    # 不得通过"同轮覆盖"泄漏进判定。
    assert verdicts[1].passed is True
    assert "原生接口 6 条样本" in verdicts[1].blocking_reason
    assert "成功 6 条" in verdicts[1].blocking_reason


def test_file_sync_50mib_native_only_unverifiable():
    # 50 兆字节档只有原生接口样本：可行通道（预签名链接）一条样本都没有，
    # 判"无法判定"，原因写明没有可行通道的样本。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 4):
        for direction in ("upload", "download"):
            samples.append(_fs(header, index, direction, 50, "native_api", 4000,
                               sha="aa", round_index=round_index))
            index += 1
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is None
    assert "没有可行通道（预签名链接）的样本" in verdicts[1].blocking_reason


def test_file_sync_1mib_judges_both_channels_merged():
    # 1 兆字节档两条通道都可行，维持合并判定：签名链接通道的失败要拖低合并
    # 成功率（12 条里 1 条失败 → 91.7% < 100% → 不达标），不能只看原生接口。
    header = _header("file_sync")
    samples = []
    index = 1
    for i in range(10):
        samples.append(_fs(header, index, "upload" if i % 2 == 0 else "download", 1,
                           "native_api", 400 + i))
        index += 1
    samples.append(_fs(header, index, "upload", 1, "presigned_url", 450)); index += 1
    samples.append(_fs(header, index, "download", 1, "presigned_url", None, success=False))
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[0].passed is False
    assert "91.7" in verdicts[0].blocking_reason


def test_file_sync_50mib_excluded_channel_partially_succeeded_note():
    # 被排除通道不是"全部失败"时，说明文字要如实写"有几条样本不计入判定"，
    # 不能照抄"全部失败"的说法。
    header = _header("file_sync")
    samples = []
    index = 1
    # 原生接口 4 条：3 成 1 败（部分成功）。
    for i in range(3):
        samples.append(_fs(header, index, "upload" if i % 2 == 0 else "download", 50,
                           "native_api", 4000, sha="aa", round_index=i + 1))
        index += 1
    samples.append(_fs(header, index, "download", 50, "native_api", None,
                       sha=None, round_index=4, success=False))
    index += 1
    # 签名链接 5 轮全部成功且一致。
    for round_index in range(1, 6):
        for direction in ("upload", "download"):
            samples.append(_fs(header, index, direction, 50, "presigned_url", 4200,
                               sha=f"sha-{round_index}", round_index=round_index))
            index += 1

    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is True
    assert "原生接口 4 条样本" in verdicts[1].blocking_reason
    assert "成功 3 条" in verdicts[1].blocking_reason


def test_file_sync_50mib_single_failed_download_does_not_break_consistency():
    # 验收允许 1% 以内的传输失败：100 轮里 99 轮往返一致、1 轮下载失败
    # （成功率 99.5%，达标）。失败轮次已由成功率约束，不再进一致率分母——
    # 否则 99/100 = 99% 会被判不达标，等于把 99% 的标准架空成 100%。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 101):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4000,
                           sha=f"sha-{round_index}", round_index=round_index))
        index += 1
        if round_index == 7:
            samples.append(_fs(header, index, "download", 50, "presigned_url", None,
                               sha=None, round_index=round_index, success=False))
        else:
            samples.append(_fs(header, index, "download", 50, "presigned_url", 4200,
                               sha=f"sha-{round_index}", round_index=round_index))
        index += 1
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is True
    assert "99 轮" in verdicts[1].blocking_reason
    assert "1 轮含失败记录" in verdicts[1].blocking_reason


def test_file_sync_roundtrip_content_corruption_is_not_exempted_by_success_rate():
    # 100 轮里 99 轮一致、1 轮下载内容与上传不一致（size_mismatch）：成功率
    # 99.5% 仍达标，但内容损坏的轮次不能被排除出一致率分母——否则一致率
    # 算出 99/99 = 100%，把真正的数据损坏误判成通过。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 101):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4000,
                           sha=f"sha-{round_index}", round_index=round_index))
        index += 1
        if round_index == 7:
            samples.append(_fs(header, index, "download", 50, "presigned_url", 4200,
                               sha="sha-corrupt", round_index=round_index,
                               success=False, error_type="size_mismatch"))
        else:
            samples.append(_fs(header, index, "download", 50, "presigned_url", 4200,
                               sha=f"sha-{round_index}", round_index=round_index))
        index += 1
    verdicts = evaluate_file_sync(None, samples)
    # 50 兆字节档是一条合并判定：成功率 199/200 = 99.5% 先过了门槛、第 95 百分位
    # 也过，走到往返一致率这一步时不能再把损坏轮次排除出分母。
    assert verdicts[1].passed is False
    assert "往返内容不一致" in verdicts[1].blocking_reason
    assert "第 7 轮" in verdicts[1].blocking_reason
    assert "不达标" in verdicts[1].blocking_reason


def test_file_sync_50mib_one_sided_rounds_unverifiable():
    # 20 轮只有上传记录、只有 1 轮有下载记录：不能静默丢掉 19 个单边轮次、
    # 按剩下 1 对判达标 → 无法判定，并写出残缺轮数。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 21):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4000,
                           sha=f"sha-{round_index}", round_index=round_index))
        index += 1
    samples.append(_fs(header, index, "download", 50, "presigned_url", 4200, sha="sha-1", round_index=1))
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is None
    assert "往返样本残缺" in verdicts[1].blocking_reason
    assert "19 轮" in verdicts[1].blocking_reason


def test_file_sync_50mib_duplicate_records_unverifiable():
    # 同一通道、同一轮、同一方向出现两条记录：无法确定该比哪一条 → 无法判定。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        for direction in ("upload", "download"):
            samples.append(_fs(header, index, direction, 50, "presigned_url", 4000,
                               sha=f"sha-{round_index}", round_index=round_index))
            index += 1
    samples.append(_fs(header, index, "upload", 50, "presigned_url", 4100, sha="sha-3", round_index=3))
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is None
    assert "往返样本重复" in verdicts[1].blocking_reason


def test_file_sync_50mib_success_without_sha_unverifiable():
    # 上传与下载都成功但下载记录没有 sha256：无法核对 → 无法判定，不能默认一致。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        samples.append(_fs(header, index, "upload", 50, "presigned_url", 4000,
                           sha=f"sha-{round_index}", round_index=round_index))
        index += 1
        samples.append(_fs(header, index, "download", 50, "presigned_url", 4200,
                           sha=None if round_index == 2 else f"sha-{round_index}", round_index=round_index))
        index += 1
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[1].passed is None
    assert "缺少 sha256" in verdicts[1].blocking_reason


def test_file_sync_1mib_success_without_duration_unverifiable():
    # 1 兆字节档成功率达标，但有一条成功样本缺耗时：不丢样本算分位 → 无法判定。
    header = _header("file_sync")
    samples = [_fs(header, i + 1, "upload", 1, "native_api", 400) for i in range(9)]
    samples.append(_fs(header, 10, "upload", 1, "native_api", None))
    verdicts = evaluate_file_sync(None, samples)
    assert verdicts[0].passed is None
    assert "缺少有效耗时" in verdicts[0].blocking_reason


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


def test_failure_recovery_recovered_without_duration_unverifiable():
    # 恢复成功、校验一致，但有一条恢复成功的样本缺耗时：不能丢掉它算分位 → 无法判定。
    header = _header("failure_recovery")
    samples = [
        _recovery(header, i + 1, "persistent_kill_recovery", True, True, 3000 if i < 4 else None)
        for i in range(5)
    ]
    verdicts = evaluate_failure_recovery(None, samples)
    assert verdicts[0].passed is None
    assert "缺少有效耗时" in verdicts[0].blocking_reason


def test_concurrency_success_without_duration_unverifiable():
    # 50 并发两簇都成功，但一簇的创建耗时缺失：不能丢掉它算分位 → 无法判定。
    header = _header("concurrency")
    samples = [_concurrency(header, 1, 50, 50, 3000), _concurrency(header, 2, 50, 50, None)]
    verdicts = evaluate_concurrency(None, samples)
    assert verdicts[0].passed is None
    assert "缺少有效耗时" in verdicts[0].blocking_reason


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


def test_runner_region_note_undeclared_when_unknown():
    # 运行机地域未声明（RunHeader 默认 unknown）：结论必须说明耗时的地域背景无法判断。
    header = _header("cold_start")
    report = build_report(header, [])
    assert report.runner_region == "unknown"
    assert "运行机地域未声明（AF_TRIAL_RUNNER_REGION）" in report.conclusion.runner_region_note


def test_runner_region_note_cross_region_warns_about_network():
    # 运行机在 cn-beijing、沙箱在 cn-hangzhou：耗时会含跨地域网络，必须提醒读者。
    header = _header("cold_start")
    header.runner_region = "cn-beijing"
    report = build_report(header, [])
    assert "试验运行机在 cn-beijing、沙箱在 cn-hangzhou" in report.conclusion.runner_region_note
    assert "跨地域" in report.conclusion.runner_region_note


def test_runner_region_note_same_region_and_json_markdown_output():
    # 运行机与沙箱同地域：说明里写同在哪个地域；两个字段与说明都要进 JSON 和 Markdown。
    header = _header("cold_start")
    header.runner_region = "cn-hangzhou"
    header.runner_host = "trial-runner-01"
    report = build_report(header, [])
    assert report.conclusion.runner_region_note == "运行机与沙箱同在 cn-hangzhou"

    as_dict = report_to_dict(report)
    assert as_dict["runner_region"] == "cn-hangzhou"
    assert as_dict["runner_host"] == "trial-runner-01"
    assert as_dict["conclusion"]["runner_region_note"] == report.conclusion.runner_region_note

    markdown = report_to_markdown(report)
    assert "trial-runner-01" in markdown
    assert "cn-hangzhou" in markdown
    assert "运行机地域说明" in markdown


def test_markdown_renders_extra_summary_and_scope_note():
    # 文字版报告要把附加汇总渲染出来（原生接口在 50 兆字节档的失败分布），
    # 并在场景抬头说明"抬头统计全部原始样本、判定按适用通道"，避免抬头
    # 成功率 50% 与下方"达标"并列却无解释。
    header = _header("file_sync")
    samples = []
    index = 1
    for round_index in range(1, 6):
        for direction in ("upload", "download"):
            samples.append(_fs(header, index, direction, 50, "native_api", None,
                               sha=None, round_index=round_index, success=False,
                               error_type="PayloadTooLarge"))
            index += 1
            samples.append(_fs(header, index, direction, 50, "presigned_url", 4000,
                               sha=f"sha-{round_index}", round_index=round_index))
            index += 1
    markdown = report_to_markdown(build_report(header, samples))
    assert "附加汇总" in markdown
    assert "| 50MiB/native_api |" in markdown
    assert "PayloadTooLarge 10" in markdown
    assert "| 50MiB/presigned_url |" in markdown
    assert "合格判定按下表各验收标准适用的分组或通道计算" in markdown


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
