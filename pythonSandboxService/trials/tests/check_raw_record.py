"""原始记录模型（trials.raw_record）的行为检查。"""

import pytest

from trials.errors import TrialError
from trials.raw_record import (
    SCENARIO_EXTRA_CLASSES,
    ColdStartExtra,
    CostExtra,
    EgressExtra,
    FileSyncExtra,
    RunHeader,
    append_jsonl,
    make_sample,
    percentile,
    read_jsonl,
    safe_error,
    write_jsonl,
)


def test_trial_error_defined_only_in_errors_module():
    # 纪律检查：异常类型只允许在 trials/errors.py 定义一次，
    # raw_record 里必须是对同一对象的再导出，不是第二份定义。
    import trials.errors as errors_module
    import trials.raw_record as raw_record_module

    assert raw_record_module.TrialError is errors_module.TrialError
    assert raw_record_module.TrialEnvironmentError is errors_module.TrialEnvironmentError


def _header(scenario: str = "cold_start") -> RunHeader:
    return RunHeader(
        run_id="20261220T000000Z-abcdef",
        scenario=scenario,
        provider="aliyun_agent_sandbox",
        region="cn-hangzhou",
        image="registry/af:v1",
        operator="tester",
        started_at="2026-12-20T00:00:00Z",
        params_snapshot={"source": "defaults"},
        results_root="/var/tmp/alphafrog-sandbox-trials/results",
    )


def test_jsonl_round_trip_keeps_chinese(tmp_path):
    path = tmp_path / "samples.jsonl"
    records = [
        {"名称": "预热模板新建", "耗时毫秒": 123, "成功": True, "嵌套": {"镜像": "1GiB"}},
        {"名称": "第二行", "空值": None, "列表": [1, 2, 3]},
    ]
    for record in records:
        append_jsonl(path, record)
    assert read_jsonl(path) == records
    # 中文必须原样落盘（ensure_ascii=False），不许转成 \uXXXX 转义序列。
    text = path.read_text(encoding="utf-8")
    assert "预热模板新建" in text
    assert "\\u" not in text


def test_write_jsonl_overwrites_and_read_handles_missing(tmp_path):
    path = tmp_path / "samples.jsonl"
    append_jsonl(path, {"a": 1})
    write_jsonl(path, [{"b": 2}])
    assert read_jsonl(path) == [{"b": 2}]
    # 文件不存在时读出空列表，而不是报错。
    assert read_jsonl(tmp_path / "missing.jsonl") == []


def test_percentile_nearest_rank():
    values = [float(n) for n in range(1, 21)]  # 1..20
    assert percentile(values, 50) == 10.0
    assert percentile(values, 95) == 19.0
    assert percentile([7.0], 95) == 7.0
    # 输入顺序不影响结果（内部必须先排序）：[20,1,10,5] 排序后 [1,5,10,20]，
    # p50 名次 = ceil(0.5*4)=2 → 第 2 个 = 5.0。
    shuffled = [20.0, 1.0, 10.0, 5.0]
    assert percentile(shuffled, 50) == 5.0
    # 空列表返回 None，不用 0 冒充。
    assert percentile([], 95) is None


def test_safe_error_redacts_non_trial_error():
    error_type, message = safe_error(ValueError("host=db.internal password=hunter2"))
    assert error_type == "ValueError"
    # 非 TrialError 的异常原文绝不外露。
    assert message == "见部署配置"
    assert "db.internal" not in message

    curated = TrialError("冷启动试验必须提供 --image")
    assert safe_error(curated) == ("TrialError", "冷启动试验必须提供 --image")


def test_make_sample_builds_common_and_extra_fields():
    header = _header("cold_start")
    extra = ColdStartExtra(
        case="warm_template_create",
        image_ref="registry/af:v1",
        image_size_gib=1.0,
        create_ms=900,
        ready_ms=1100,
        sandbox_id="sbx-1",
    )
    sample = make_sample(
        header, 1, extra, duration_ms=1100, success=True, raw_ref="run-1/raw/001.txt"
    )
    assert sample.run_id == header.run_id
    assert sample.scenario == "cold_start"
    assert sample.sample_index == 1
    assert sample.duration_ms == 1100
    assert sample.error_type is None
    assert sample.extra["case"] == "warm_template_create"
    assert sample.extra["image_size_gib"] == 1.0
    assert sample.recorded_at  # 落盘时间自动补 UTC ISO 字符串


def test_make_sample_rejects_mismatched_extra():
    header = _header("cold_start")
    wrong_extra = CostExtra(
        billing_seconds=600,
        public_unit_price="0.000006",
        estimated_amount="0.0036",
        actual_bill_amount=None,
        paused_seconds=None,
        paused_saving_amount=None,
        bill_source=None,
        pause_mode="no_pause",
    )
    with pytest.raises(TrialError, match="不匹配"):
        make_sample(header, 1, wrong_extra)


def test_make_sample_rejects_unknown_scenario():
    header = _header("cold_start")
    header.scenario = "not_a_scenario"
    with pytest.raises(TrialError, match="未知的试验场景"):
        make_sample(header, 1, ColdStartExtra(case="warm_template_create", image_ref="i", image_size_gib=1.0, create_ms=1, ready_ms=1, sandbox_id=None))


def test_file_sync_extra_field_contract():
    # 字段集合是与其他团队（平台 02）对齐的契约，改动前必须同步。
    extra = FileSyncExtra(
        direction="upload",
        size_mib=50,
        size_bytes=50 * 1024 * 1024,
        transfer_mode="presigned_url",
        access_mode="write_only",
        started_at="2026-12-20T00:00:00Z",
        finished_at="2026-12-20T00:00:04Z",
        sha256="deadbeef",
        round_index=3,
    )
    assert set(extra.to_dict()) == {
        "direction",
        "size_mib",
        "size_bytes",
        "transfer_mode",
        "access_mode",
        "started_at",
        "finished_at",
        "sha256",
        "round_index",
    }


def test_scenario_extra_classes_cover_all_scenarios():
    from trials.acceptance import SCENARIOS

    assert set(SCENARIO_EXTRA_CLASSES) == set(SCENARIOS)
