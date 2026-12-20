"""试验参数（trials.trial_params）的行为检查：默认值、校验、Nacos 拉取。"""

import json
import sys
import types
from pathlib import Path

import pytest

from trials.errors import TrialError
from trials.trial_params import (
    DEFAULT_TRIAL_PARAMS,
    is_forbidden_nacos_data_id,
    is_forbidden_nacos_group,
    load_trial_params,
    resolve_nacos_cache_dir,
    validate_params_payload,
)

SNAPSHOT_JSON_KEYS = {
    "coldStartSampleCount",
    "idleThresholdSeconds",
    "maxInstanceTtlSeconds",
    "pauseThresholdSeconds",
    "fileSyncRounds",
}


def test_defaults_when_nacos_env_absent(monkeypatch):
    monkeypatch.delenv("AF_TRIAL_NACOS_ADDRESS", raising=False)
    params, warnings = load_trial_params()
    assert params.source == "defaults"
    assert params.source_revision is None
    assert warnings == []
    assert params.cold_start_sample_count == 30
    assert params.idle_threshold_seconds == 20
    assert params.max_instance_ttl_seconds == 60
    assert params.pause_threshold_seconds == 20
    assert params.file_sync_rounds == 20


def test_snapshot_uses_camel_case_json_keys():
    snapshot = DEFAULT_TRIAL_PARAMS.to_snapshot_dict()
    assert set(snapshot) == SNAPSHOT_JSON_KEYS | {"source", "source_revision"}
    assert snapshot["coldStartSampleCount"] == 30
    assert snapshot["pauseThresholdSeconds"] == 20
    assert snapshot["maxInstanceTtlSeconds"] == 60
    assert snapshot["source"] == "defaults"
    assert snapshot["source_revision"] is None


def test_valid_payload_with_coercion():
    payload = {
        "coldStartSampleCount": "12",  # 字符串数字要能转成 int
        "idleThresholdSeconds": 20,
        "maxInstanceTtlSeconds": 90,
        "pauseThresholdSeconds": 25,
        "fileSyncRounds": 5,
    }
    params, warnings = validate_params_payload(payload)
    assert warnings == []
    assert params.cold_start_sample_count == 12
    assert params.max_instance_ttl_seconds == 90
    assert params.pause_threshold_seconds == 25
    assert params.file_sync_rounds == 5


def test_pause_threshold_bounds_inclusive():
    # 文档区间 [20, 30] 闭区间：端点 20/30 和中间值 25 都合法。
    for ok_value in (20, 25, 30):
        params, _ = validate_params_payload({"pauseThresholdSeconds": ok_value})
        assert params.pause_threshold_seconds == ok_value


def test_pause_threshold_out_of_bounds_raises():
    for bad_value in (19, 31, 0, 100):
        with pytest.raises(TrialError, match="pauseThresholdSeconds"):
            validate_params_payload({"pauseThresholdSeconds": bad_value})


def test_bad_values_raise_with_chinese_message():
    bad_payloads = (
        {"coldStartSampleCount": 0},        # 必须是正整数
        {"fileSyncRounds": -3},             # 负数
        {"idleThresholdSeconds": "abc"},    # 非数字
        {"maxInstanceTtlSeconds": True},    # 布尔值不是合法整数
        {"coldStartSampleCount": 2.5},      # 非整数字面量
    )
    for payload in bad_payloads:
        with pytest.raises(TrialError) as exc_info:
            validate_params_payload(payload)
        # 消息必须是中文的人话，而不是异常原文。
        assert "试验配置项" in str(exc_info.value)


def test_unknown_keys_become_warnings_not_failure():
    params, warnings = validate_params_payload(
        {"noSuchKey": 1, "coldStartSampleCount": 3, "typoCount": 7}
    )
    assert params.cold_start_sample_count == 3
    joined = "\n".join(warnings)
    assert "noSuchKey" in joined
    assert "typoCount" in joined


def _install_fake_nacos(monkeypatch, client_cls):
    fake_module = types.ModuleType("nacos")
    fake_module.NacosClient = client_cls
    monkeypatch.setitem(sys.modules, "nacos", fake_module)


def _use_tmp_cache_dir(monkeypatch, tmp_path):
    """给 Nacos 拉取类测试一个仓库之外的缓存目录，避免依赖宿主机的结果根目录。"""
    cache_dir = tmp_path / "nacos-cache"
    monkeypatch.setenv("AF_TRIAL_NACOS_CACHE_DIR", str(cache_dir))
    return cache_dir


def test_nacos_pull_returns_params_with_revision(monkeypatch, tmp_path):
    raw = json.dumps({"coldStartSampleCount": 5, "pauseThresholdSeconds": 30})
    captured: dict = {}

    class FakeClient:
        # 调用形状与 nacos-sdk-python==0.1.14 一致：构造函数带 logDir，
        # get_config 带 no_snapshot 关键字参数。
        def __init__(self, server_addresses=None, namespace=None, username=None,
                     password=None, logDir=None):
            captured["server_addresses"] = server_addresses
            captured["username"] = username
            captured["logDir"] = logDir

        def get_config(self, data_id, group, no_snapshot=None):
            captured["data_id"] = data_id
            captured["group"] = group
            captured["no_snapshot"] = no_snapshot
            # 两个缓存属性在构造后被改指到缓存目录之下，get_config 时已生效。
            captured["failover_base"] = self.failover_base
            captured["snapshot_base"] = self.snapshot_base
            return raw

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    cache_dir = _use_tmp_cache_dir(monkeypatch, tmp_path)

    params, warnings = load_trial_params()
    assert warnings == []
    # 地址没有端口时要补默认端口 8848。
    assert captured["server_addresses"] == "http://nacos.example.com:8848"
    assert captured["data_id"] == "sandbox-trial.json"
    assert captured["group"] == "trial-group"
    assert params.source == "nacos"
    assert params.source_revision is not None
    assert len(params.source_revision) == 16
    # source_revision 必须是原始内容（未解析的 JSON 字符串）的 sha256 前 16 位。
    import hashlib

    expected = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]
    assert params.source_revision == expected
    assert params.cold_start_sample_count == 5
    assert params.pause_threshold_seconds == 30

    # SDK 的日志与配置缓存必须落在指定缓存目录之下（仓库之外），不许用
    # SDK 默认位置（~/logs/nacos/ 与当前目录的 nacos-data/）。
    assert captured["logDir"] == str(cache_dir / "logs")
    assert captured["failover_base"] == str(cache_dir / "data")
    assert captured["snapshot_base"] == str(cache_dir / "snapshot")
    for value in (captured["logDir"], captured["failover_base"], captured["snapshot_base"]):
        assert Path(value).is_absolute()
    # get_config 必须带 no_snapshot=True：不读旧快照回退、不写新快照。
    assert captured["no_snapshot"] is True


def test_nacos_cache_dir_defaults_under_results_root(monkeypatch, tmp_path):
    # 未显式设置 AF_TRIAL_NACOS_CACHE_DIR 时，缓存目录默认落在结果根目录下的
    # _cache/nacos（结果根目录本来就被要求在仓库之外）。
    captured: dict = {}

    class FakeClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group, no_snapshot=None):
            captured["failover_base"] = self.failover_base
            captured["snapshot_base"] = self.snapshot_base
            return json.dumps({"fileSyncRounds": 4})

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.delenv("AF_TRIAL_NACOS_CACHE_DIR", raising=False)
    results_root = tmp_path / "results"
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")

    resolved = resolve_nacos_cache_dir()
    assert resolved == (results_root / "_cache" / "nacos").resolve()
    load_trial_params()  # 不抛错即说明缓存目录解析与校验通过
    # 默认位置同样要落到缓存目录下的绝对子目录。
    assert captured["failover_base"] == str(results_root / "_cache" / "nacos" / "data")
    assert captured["snapshot_base"] == str(results_root / "_cache" / "nacos" / "snapshot")


def test_nacos_cache_dir_inside_git_worktree_rejected(monkeypatch, tmp_path):
    # 缓存目录哪怕显式指定，也不能放进任何 Git 工作树（会污染构建上下文）。
    repo = tmp_path / "some-repo"
    repo.mkdir()
    import subprocess

    subprocess.run(["git", "init", "-q", str(repo)], check=True, capture_output=True)
    monkeypatch.setenv("AF_TRIAL_NACOS_CACHE_DIR", str(repo / "nacos-cache"))
    with pytest.raises(TrialError, match="代码仓库"):
        resolve_nacos_cache_dir()


def test_nacos_cache_dir_requires_explicit_or_results_root(monkeypatch):
    # 两个环境变量都没有：拒绝退回 SDK 默认位置（当前目录的 nacos-data/）。
    monkeypatch.delenv("AF_TRIAL_NACOS_CACHE_DIR", raising=False)
    monkeypatch.delenv("AF_TRIAL_RESULTS_ROOT", raising=False)
    with pytest.raises(TrialError, match="AF_TRIAL_NACOS_CACHE_DIR"):
        resolve_nacos_cache_dir()


def test_nacos_address_with_explicit_port_not_rewritten(monkeypatch, tmp_path):
    class FakeClient:
        def __init__(self, server_addresses=None, **kwargs):
            FakeClient.captured_address = server_addresses

        def get_config(self, data_id, group, no_snapshot=None):
            # 内容必须带至少一个已知键，否则会先被"疑似拉错配置"拦下。
            return json.dumps({"fileSyncRounds": 4})

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com:18848")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    _use_tmp_cache_dir(monkeypatch, tmp_path)
    load_trial_params()
    assert FakeClient.captured_address == "http://nacos.example.com:18848"


def test_forbidden_data_id_matches_production_and_lane_chain():
    # 生产沙箱服务的配置标识本体，以及泳道候选链写法（泳道名.生产配置名）。
    assert is_forbidden_nacos_data_id("python-sandbox.json")
    assert is_forbidden_nacos_data_id("lane-x.python-sandbox.json")
    assert is_forbidden_nacos_data_id("  Python-Sandbox.JSON  ")  # 大小写与空白不敏感
    assert not is_forbidden_nacos_data_id("sandbox-trial.json")
    assert not is_forbidden_nacos_data_id("my-python-sandbox.backup.json")


def test_forbidden_group_matches_production_and_default():
    assert is_forbidden_nacos_group("alphafrog-config")
    assert is_forbidden_nacos_group("alphafrog-beta-config")
    assert is_forbidden_nacos_group("DEFAULT_GROUP")
    assert is_forbidden_nacos_group("default_group")  # 不区分大小写
    assert is_forbidden_nacos_group(" Alphafrog-Config ")
    assert not is_forbidden_nacos_group("trial-group")
    assert not is_forbidden_nacos_group("")


def test_forbidden_data_id_raises_before_any_request(monkeypatch):
    # 生产配置标识必须在发请求之前拦下：试验不得读取生产配置。
    class ShouldNotBeConstructed:
        def __init__(self, **kwargs):
            raise AssertionError("不应该构造 NacosClient：生产配置标识应提前被拦截")

        def get_config(self, data_id, group, no_snapshot=None):
            raise AssertionError("不应该发起拉取")

    _install_fake_nacos(monkeypatch, ShouldNotBeConstructed)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    for bad in ("python-sandbox.json", "lane-x.python-sandbox.json"):
        monkeypatch.setenv("AF_TRIAL_NACOS_DATA_ID", bad)
        with pytest.raises(TrialError, match="生产沙箱服务的配置标识"):
            load_trial_params()


def test_forbidden_group_raises_before_any_request(monkeypatch):
    class ShouldNotBeConstructed:
        def __init__(self, **kwargs):
            raise AssertionError("不应该构造 NacosClient：生产/默认分组应提前被拦截")

        def get_config(self, data_id, group, no_snapshot=None):
            raise AssertionError("不应该发起拉取")

    _install_fake_nacos(monkeypatch, ShouldNotBeConstructed)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.delenv("AF_TRIAL_NACOS_DATA_ID", raising=False)
    for bad in ("alphafrog-config", "alphafrog-beta-config", "DEFAULT_GROUP", "default_group"):
        monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", bad)
        with pytest.raises(TrialError, match="试验不得使用"):
            load_trial_params()


def test_payload_without_any_known_key_raises(monkeypatch, tmp_path):
    # 拉到的配置里一个试验参数键都没有：静默用默认值会伪装成配置成功，
    # 必须当场失败并提示疑似拉错配置。
    class FakeClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group, no_snapshot=None):
            return json.dumps({"someOtherService": {"port": 8848}, "typoKey": 1})

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    _use_tmp_cache_dir(monkeypatch, tmp_path)
    with pytest.raises(TrialError, match="疑似拉错配置"):
        load_trial_params()


def test_payload_empty_dict_also_raises(monkeypatch, tmp_path):
    # 空配置同样一个已知键都没有：不能当"全部用默认值"处理。
    class FakeClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group, no_snapshot=None):
            return json.dumps({})

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    _use_tmp_cache_dir(monkeypatch, tmp_path)
    with pytest.raises(TrialError, match="疑似拉错配置"):
        load_trial_params()


def test_nacos_address_without_group_raises(monkeypatch):
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.delenv("AF_TRIAL_NACOS_GROUP", raising=False)
    with pytest.raises(TrialError, match="AF_TRIAL_NACOS_GROUP"):
        load_trial_params()


def test_sdk_exception_message_is_redacted(monkeypatch, tmp_path):
    secret_text = (
        "connect failed http://user:secret@nacos-internal.svc:8848/nacos?token=abc123"
    )

    class BrokenClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group, no_snapshot=None):
            raise RuntimeError(secret_text)

    _install_fake_nacos(monkeypatch, BrokenClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    _use_tmp_cache_dir(monkeypatch, tmp_path)
    with pytest.raises(TrialError) as exc_info:
        load_trial_params()
    message = str(exc_info.value)
    # 消息是固定的人话，SDK 异常原文（含地址与凭据）一个字都不能漏出来。
    assert "读取试验配置失败" in message
    assert "secret" not in message
    assert "nacos-internal" not in message
    assert "token=abc123" not in message


def test_missing_config_on_server_raises_same_safe_message(monkeypatch, tmp_path):
    # Nacos 上没有这份配置时 SDK 返回 None，同样按读取失败处理。
    class EmptyClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group, no_snapshot=None):
            return None

    _install_fake_nacos(monkeypatch, EmptyClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    _use_tmp_cache_dir(monkeypatch, tmp_path)
    with pytest.raises(TrialError, match="读取试验配置失败"):
        load_trial_params()
