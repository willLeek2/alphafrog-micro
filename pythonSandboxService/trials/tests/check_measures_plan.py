"""六个测量桩的采样计划（plan）与占位行为（run）检查。"""

import dataclasses

import pytest

from trials.errors import TrialError
from trials.measures_registry import MEASURES
from trials.providers.aliyun_agent_sandbox import AliyunAgentSandboxProvider
from trials.raw_record import RunHeader
from trials.trial_params import DEFAULT_TRIAL_PARAMS

from trials.measure_cold_start import plan as cold_start_plan
from trials.measure_cost import plan as cost_plan
from trials.measure_file_sync import plan as file_sync_plan
from trials.measure_concurrency import plan as concurrency_plan
from trials.measure_egress import plan as egress_plan
from trials.measure_failure_recovery import plan as failure_recovery_plan


def _params(**overrides):
    return dataclasses.replace(DEFAULT_TRIAL_PARAMS, **overrides)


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


def _plan_kwargs(scenario: str):
    """每个场景的 plan() 必填参数。"""
    return {
        "cold_start": {"image_ref": "registry/af:v1"},
        "file_sync": {"data_size_mib": 50},
        "concurrency": {"concurrency": 50},
    }.get(scenario, {})


def test_cold_start_plan_two_buckets_three_cases_times_sample_count():
    params = _params(cold_start_sample_count=7)
    plan = cold_start_plan(params, image_ref="registry/af:v1")
    assert plan.total_samples == 2 * 3 * 7
    assert len(plan.groups) == 6
    cases = {group["case"] for group in plan.groups}
    assert cases == {"warm_template_create", "pause_resume", "cold_create_no_cache"}
    sizes = {group["image_size_gib"] for group in plan.groups}
    assert sizes == {1.0, 3.0}
    # 每组样本数等于 cold_start_sample_count。
    assert all(group["sample_count"] == 7 for group in plan.groups)


def test_cold_start_plan_requires_image_ref():
    with pytest.raises(TrialError):
        cold_start_plan(DEFAULT_TRIAL_PARAMS, image_ref=None)


def test_file_sync_plan_50_mib_covers_both_transfer_modes():
    params = _params(file_sync_rounds=4)
    plan = file_sync_plan(params, data_size_mib=50)
    modes = {group["transfer_mode"] for group in plan.groups}
    assert modes == {"native_api", "presigned_url"}
    directions = {group["direction"] for group in plan.groups}
    assert directions == {"upload", "download"}
    assert plan.total_samples == 2 * 2 * 4
    assert all(group["size_bytes"] == 50 * 1024 * 1024 for group in plan.groups)
    # 只读/只写要与方向一致：download 只读、upload 只写。
    for group in plan.groups:
        expected = "read_only" if group["direction"] == "download" else "write_only"
        assert group["access_mode"] == expected


def test_file_sync_plan_1_mib_native_api_only():
    plan = file_sync_plan(DEFAULT_TRIAL_PARAMS, data_size_mib=1)
    modes = {group["transfer_mode"] for group in plan.groups}
    assert modes == {"native_api"}
    assert plan.total_samples == 2 * DEFAULT_TRIAL_PARAMS.file_sync_rounds


def test_file_sync_plan_rejects_bad_size():
    with pytest.raises(TrialError):
        file_sync_plan(DEFAULT_TRIAL_PARAMS, data_size_mib=10)


def test_concurrency_plan_requested_matches_input():
    for concurrency in (50, 100):
        plan = concurrency_plan(DEFAULT_TRIAL_PARAMS, concurrency=concurrency)
        assert plan.groups[0]["requested"] == concurrency
        assert plan.total_samples == 1
    with pytest.raises(TrialError):
        concurrency_plan(DEFAULT_TRIAL_PARAMS, concurrency=75)


def test_cost_plan_two_groups_deep_pause_vs_no_pause():
    plan = cost_plan(DEFAULT_TRIAL_PARAMS)
    pause_modes = {group["pause_mode"] for group in plan.groups}
    assert pause_modes == {"explicit_deep_pause", "no_pause"}
    assert plan.total_samples == 2
    assert all(group["total_seconds"] == 600 for group in plan.groups)


def test_failure_recovery_plan_two_kinds():
    plan = failure_recovery_plan(DEFAULT_TRIAL_PARAMS)
    kinds = {group["scenario_kind"] for group in plan.groups}
    assert kinds == {"ephemeral_kill_control", "persistent_kill_recovery"}


def test_egress_plan_covers_whitelist_and_three_bypass_kinds():
    plan = egress_plan(DEFAULT_TRIAL_PARAMS)
    bypass_attempts = {group["bypass_attempt"] for group in plan.groups}
    assert bypass_attempts == {"none", "direct_ip", "dns_override"}
    whitelist_groups = [group for group in plan.groups if group["in_whitelist"]]
    assert len(whitelist_groups) == 1
    # 骨架阶段目标必须是占位字符串，防止有人把占位当真跑出去。
    assert all("待试验环境提供" in group["target"] for group in plan.groups)


def test_pending_measure_runs_are_still_stubs():
    # 冷启动与文件同步的真实采集已实现（见 check_cold_start.py /
    # check_file_sync.py / check_aliyun_adapter.py）；其余四个场景仍是
    # "待试验环境"占位，这里逐个确认占位还在，防止有人误以为它们能出数。
    provider = AliyunAgentSandboxProvider(region="cn-hangzhou")
    pending_scenarios = ("cost", "failure_recovery", "egress", "concurrency")
    for scenario in pending_scenarios:
        module = MEASURES[scenario]
        params = DEFAULT_TRIAL_PARAMS
        plan = module.plan(params, **_plan_kwargs(scenario))
        assert plan.total_samples >= 1
        with pytest.raises(NotImplementedError, match="待试验环境"):
            module.run(_header(scenario), provider, params, plan)


def test_implemented_measure_runs_are_no_longer_stubs():
    # 反向确认：冷启动与文件同步的 run 不再是 NotImplementedError 占位。
    # 用"零采集"的手工计划跑通（不触发任何真实沙箱操作，也不需要开发包）。
    from trials.measure_cold_start import SamplePlan as ColdStartPlan
    from trials.measure_file_sync import SamplePlan as FileSyncPlan

    provider = AliyunAgentSandboxProvider(region="cn-hangzhou")
    cold_plan = ColdStartPlan(
        description="零采集计划",
        groups=[{"case": "warm_template_create", "image_ref": "registry/af:v1", "sample_count": 0}],
        total_samples=0,
    )
    assert MEASURES["cold_start"].run(_header("cold_start"), provider, DEFAULT_TRIAL_PARAMS, cold_plan) == []
    sync_plan = FileSyncPlan(description="零采集计划", groups=[], total_samples=0)
    assert MEASURES["file_sync"].run(_header("file_sync"), provider, DEFAULT_TRIAL_PARAMS, sync_plan) == []


def test_measures_registry_matches_scenario_names():
    # 注册表的键必须与各模块声明 SCENARIO 一致，且覆盖全部六个场景。
    assert len(MEASURES) == 6
    for scenario, module in MEASURES.items():
        assert module.SCENARIO == scenario
