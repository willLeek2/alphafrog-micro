"""环境守卫（trials.trial_env）的行为检查。"""

import subprocess

import pytest

from trials.errors import TrialEnvironmentError
from trials.trial_env import (
    assert_sandbox_reached_directly,
    assert_trial_only,
    inside_git_worktree,
    resolve_output_dir,
)


def test_assert_trial_only_without_flag_raises():
    with pytest.raises(TrialEnvironmentError, match="--confirm-trial-only"):
        assert_trial_only(False)


def test_assert_trial_only_with_flag_passes():
    # 带上确认标记时不应抛异常（守卫放行）。
    assert_trial_only(True)


def test_results_root_env_missing_raises(monkeypatch, tmp_path):
    monkeypatch.delenv("AF_TRIAL_RESULTS_ROOT", raising=False)
    with pytest.raises(TrialEnvironmentError, match="AF_TRIAL_RESULTS_ROOT"):
        resolve_output_dir(str(tmp_path / "out"))


def test_output_outside_results_root_raises(monkeypatch, tmp_path):
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(tmp_path / "results"))
    outside = tmp_path / "elsewhere" / "out"
    with pytest.raises(TrialEnvironmentError, match="不在试验结果根目录内"):
        resolve_output_dir(str(outside))


def test_output_inside_git_repo_raises(monkeypatch, tmp_path):
    # 场景：结果根目录被错误地建在某个 Git 仓库里（比如有人把 results/
    # 直接指到了代码仓库内部）。此时输出虽然在根目录内，但守卫仍要拦下。
    repo = tmp_path / "some-repo"
    repo.mkdir()
    subprocess.run(["git", "init", "-q", str(repo)], check=True, capture_output=True)
    results_root = repo / "results"
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    out = results_root / "run-1"
    with pytest.raises(TrialEnvironmentError, match="代码仓库"):
        resolve_output_dir(str(out))


def test_existing_report_json_rejects_overwrite(monkeypatch, tmp_path):
    results_root = tmp_path / "results"
    out = results_root / "run-1"
    out.mkdir(parents=True)
    (out / "report.json").write_text("{}", encoding="utf-8")
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    with pytest.raises(TrialEnvironmentError, match="拒绝覆盖"):
        resolve_output_dir(str(out))


def test_existing_jsonl_rejects_overwrite(monkeypatch, tmp_path):
    results_root = tmp_path / "results"
    out = results_root / "run-1"
    out.mkdir(parents=True)
    (out / "samples.jsonl").write_text("{}\n", encoding="utf-8")
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    with pytest.raises(TrialEnvironmentError, match="拒绝覆盖"):
        resolve_output_dir(str(out))


def test_happy_path_returns_resolved_path_without_creating(monkeypatch, tmp_path):
    results_root = tmp_path / "results"
    results_root.mkdir()
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    out = results_root / "run-1"
    resolved = resolve_output_dir(str(out))
    assert resolved.is_absolute()
    assert resolved == (results_root / "run-1").resolve()
    # 守卫只校验不创建：目录此时还不存在，创建留给 run_trial。
    assert not resolved.exists()


def test_inside_git_worktree_detects_git_file_and_dir(tmp_path):
    # 仓库外：不是 git 工作树。
    plain = tmp_path / "plain"
    plain.mkdir()
    assert not inside_git_worktree(plain)
    # .git 是目录（常规仓库）。
    repo_dir = tmp_path / "repo-dir"
    (repo_dir / ".git").mkdir(parents=True)
    assert inside_git_worktree(repo_dir / "sub")
    # .git 是文件（git worktree / 子模块的形态）。
    repo_file = tmp_path / "repo-file"
    repo_file.mkdir()
    (repo_file / ".git").write_text("gitdir: /somewhere/else\n", encoding="utf-8")
    assert inside_git_worktree(repo_file / "deep" / "deeper")


def test_direct_egress_without_proxy_passes():
    # 没有任何代理变量：直接放行。
    assert_sandbox_reached_directly({})


def test_direct_egress_rejects_proxy_without_no_proxy():
    # 测试机设了 http_proxy/https_proxy 却没把沙箱域名排除：拒绝，并说清怎么改。
    with pytest.raises(TrialEnvironmentError, match="NO_PROXY"):
        assert_sandbox_reached_directly({"https_proxy": "http://127.0.0.1:7890"})


@pytest.mark.parametrize(
    "no_proxy",
    [
        ".sandbox.aliyuncs.com",
        "sandbox.aliyuncs.com",
        "aliyuncs.com",
        "api.cn-beijing.sandbox.aliyuncs.com",
        "localhost,127.0.0.1,.sandbox.aliyuncs.com",
        "*",
    ],
)
def test_direct_egress_accepts_no_proxy_covering_sandbox(no_proxy):
    # NO_PROXY 覆盖沙箱域名（更宽、相等、更具体、写在列表里、全排除）都放行；
    # 大小写变量名两种写法都认。
    assert_sandbox_reached_directly({"HTTPS_PROXY": "http://127.0.0.1:7890", "NO_PROXY": no_proxy})
    assert_sandbox_reached_directly({"https_proxy": "http://127.0.0.1:7890", "no_proxy": no_proxy})


def test_direct_egress_rejects_unrelated_no_proxy():
    # NO_PROXY 只排除了别的域名，沙箱仍会走代理：拒绝。
    with pytest.raises(TrialEnvironmentError, match="https_proxy"):
        assert_sandbox_reached_directly(
            {"https_proxy": "http://127.0.0.1:7890", "NO_PROXY": "localhost,127.0.0.1,.example.com"}
        )
