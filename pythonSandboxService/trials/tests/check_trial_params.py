"""试验参数（trials.trial_params）的行为检查：默认值、校验、Nacos 拉取。"""

import json
import sys
import types

import pytest

from trials.errors import TrialError
from trials.trial_params import (
    DEFAULT_TRIAL_PARAMS,
    load_trial_params,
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


def test_nacos_pull_returns_params_with_revision(monkeypatch):
    raw = json.dumps({"coldStartSampleCount": 5, "pauseThresholdSeconds": 30})
    captured: dict = {}

    class FakeClient:
        def __init__(self, server_addresses=None, namespace=None, username=None, password=None):
            captured["server_addresses"] = server_addresses
            captured["username"] = username

        def get_config(self, data_id, group):
            captured["data_id"] = data_id
            captured["group"] = group
            return raw

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")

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


def test_nacos_address_with_explicit_port_not_rewritten(monkeypatch):
    class FakeClient:
        def __init__(self, server_addresses=None, **kwargs):
            FakeClient.captured_address = server_addresses

        def get_config(self, data_id, group):
            return json.dumps({})

    _install_fake_nacos(monkeypatch, FakeClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com:18848")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    load_trial_params()
    assert FakeClient.captured_address == "http://nacos.example.com:18848"


def test_nacos_address_without_group_raises(monkeypatch):
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.delenv("AF_TRIAL_NACOS_GROUP", raising=False)
    with pytest.raises(TrialError, match="AF_TRIAL_NACOS_GROUP"):
        load_trial_params()


def test_sdk_exception_message_is_redacted(monkeypatch):
    secret_text = (
        "connect failed http://user:secret@nacos-internal.svc:8848/nacos?token=abc123"
    )

    class BrokenClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group):
            raise RuntimeError(secret_text)

    _install_fake_nacos(monkeypatch, BrokenClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    with pytest.raises(TrialError) as exc_info:
        load_trial_params()
    message = str(exc_info.value)
    # 消息是固定的人话，SDK 异常原文（含地址与凭据）一个字都不能漏出来。
    assert "读取试验配置失败" in message
    assert "secret" not in message
    assert "nacos-internal" not in message
    assert "token=abc123" not in message


def test_missing_config_on_server_raises_same_safe_message(monkeypatch):
    # Nacos 上没有这份配置时 SDK 返回 None，同样按读取失败处理。
    class EmptyClient:
        def __init__(self, **kwargs):
            pass

        def get_config(self, data_id, group):
            return None

    _install_fake_nacos(monkeypatch, EmptyClient)
    monkeypatch.setenv("AF_TRIAL_NACOS_ADDRESS", "nacos.example.com")
    monkeypatch.setenv("AF_TRIAL_NACOS_GROUP", "trial-group")
    with pytest.raises(TrialError, match="读取试验配置失败"):
        load_trial_params()
