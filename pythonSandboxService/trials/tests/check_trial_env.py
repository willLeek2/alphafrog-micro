"""环境守卫（trials.trial_env）的行为检查。"""

import subprocess

import pytest

from trials.errors import TrialEnvironmentError
from trials.trial_env import (
    assert_not_production_environment,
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


def test_header_json_only_rejects_overwrite(monkeypatch, tmp_path):
    # 场景：上次运行在测量阶段中断，目录里只留下运行头部（header.json），
    # 样本与报告都还没生成。旧的校验只看 report.json / *.jsonl，对这种目录
    # 放行，第二次运行会静默覆盖上一次的运行头记录；现在目录非空即拒绝。
    results_root = tmp_path / "results"
    out = results_root / "run-1"
    out.mkdir(parents=True)
    (out / "header.json").write_text("{}", encoding="utf-8")
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    with pytest.raises(TrialEnvironmentError, match="拒绝覆盖") as exc_info:
        resolve_output_dir(str(out))
    # 错误消息要列出目录里已有的条目名，方便人看清楚拦的是什么。
    assert "header.json" in str(exc_info.value)


def test_any_unrelated_entry_rejects_overwrite(monkeypatch, tmp_path):
    # 目录里哪怕是无关文件（比如有人手动放了 README），也不能覆盖——
    # "非空即拒绝"不判断文件类型，避免下一个"漏看的文件名"重演。
    results_root = tmp_path / "results"
    out = results_root / "run-1"
    out.mkdir(parents=True)
    (out / "notes.txt").write_text("上次中断留下的临时笔记", encoding="utf-8")
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    with pytest.raises(TrialEnvironmentError, match="notes.txt"):
        resolve_output_dir(str(out))


def test_existing_empty_dir_is_allowed(monkeypatch, tmp_path):
    # 目录存在但为空：放行（run_trial 稍后用 exist_ok=True 创建并写入）。
    results_root = tmp_path / "results"
    out = results_root / "run-1"
    out.mkdir(parents=True)
    monkeypatch.setenv("AF_TRIAL_RESULTS_ROOT", str(results_root))
    resolved = resolve_output_dir(str(out))
    assert resolved == out.resolve()


def test_assert_not_production_environment_flags_prod_values():
    # 常见环境标识里任何一个带 prod（不区分大小写）都要拒绝，消息点名变量与取值。
    for name, value in (
        ("AF_ENV", "production"),
        ("APP_ENV", "prod"),
        ("DEPLOY_ENV", "Production"),
        ("ALPHAFROG_ENV", "preprod"),
        ("SPRING_PROFILES_ACTIVE", "prod,mysql"),
        ("AF_TRIAL_PROVIDER_PROFILE", "production"),
    ):
        with pytest.raises(TrialEnvironmentError, match="检测到生产环境标识"):
            assert_not_production_environment({name: value})
        with pytest.raises(TrialEnvironmentError, match=f"{name}={value}"):
            assert_not_production_environment({name: value})


def test_assert_not_production_environment_ignores_non_prod_and_empty():
    # 非 prod 取值、空串、未设置都不拦：这里只做反向检查，正向的"必须等于
    # trial"由提供方自己校验，两边分工不同。
    assert_not_production_environment({
        "AF_ENV": "trial",
        "APP_ENV": "staging",
        "DEPLOY_ENV": "",
        "ALPHAFROG_ENV": "dev",
        "SPRING_PROFILES_ACTIVE": "default",
        "AF_TRIAL_PROVIDER_PROFILE": "trial",
    })
    assert_not_production_environment({})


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
        "localhost,127.0.0.1,.sandbox.aliyuncs.com",
        "*",
    ],
)
def test_direct_egress_accepts_no_proxy_covering_sandbox(no_proxy):
    # NO_PROXY 覆盖整个沙箱域名后缀（相等、更宽、写在列表里、全排除）都放行；
    # 大小写变量名两种写法都认。
    assert_sandbox_reached_directly({"HTTPS_PROXY": "http://127.0.0.1:7890", "NO_PROXY": no_proxy})
    assert_sandbox_reached_directly({"https_proxy": "http://127.0.0.1:7890", "no_proxy": no_proxy})


@pytest.mark.parametrize(
    "no_proxy",
    [
        # 只排除控制面接入点：数据面域名 <地域>.sandbox.aliyuncs.com 与实例子
        # 域名不在它的覆盖范围内，请求仍会走代理被钥匙的来源地址允许名单拒绝。
        "api.cn-beijing.sandbox.aliyuncs.com",
        "api.cn-beijing.sandbox.aliyuncs.com,cn-beijing.sandbox.aliyuncs.com",
        ".example.com",
        "",
    ],
)
def test_direct_egress_rejects_partial_no_proxy(no_proxy):
    # 比后缀更具体的条目只挡住了部分主机，不算覆盖：拒绝，让人改写成整个后缀。
    with pytest.raises(TrialEnvironmentError, match="NO_PROXY"):
        assert_sandbox_reached_directly({"https_proxy": "http://127.0.0.1:7890", "NO_PROXY": no_proxy})


def test_direct_egress_rejects_unrelated_no_proxy():
    # NO_PROXY 只排除了别的域名，沙箱仍会走代理：拒绝。
    with pytest.raises(TrialEnvironmentError, match="https_proxy"):
        assert_sandbox_reached_directly(
            {"https_proxy": "http://127.0.0.1:7890", "NO_PROXY": "localhost,127.0.0.1,.example.com"}
        )


def test_direct_egress_both_spellings_covering_passes():
    # 大小写两个写法都非空且都覆盖沙箱域名：放行。
    assert_sandbox_reached_directly(
        {
            "https_proxy": "http://127.0.0.1:7890",
            "no_proxy": "localhost,127.0.0.1,.sandbox.aliyuncs.com",
            "NO_PROXY": "sandbox.aliyuncs.com",
        }
    )


def test_direct_egress_lowercase_shadows_uppercase_so_both_must_cover():
    # 测试机的真实场景：机器原本带小写 no_proxy="localhost,127.0.0.1"，操作者按提示
    # 只设置了 大写 NO_PROXY=.sandbox.aliyuncs.com。请求库按环境变量顺序只采用其中
    # 一个，实际请求很可能仍走代理、被钥匙的来源地址允许名单拒绝；前置检查不能
    # 因为大写的那个覆盖了就放行。拒绝，并点名要改小写 no_proxy。
    with pytest.raises(TrialEnvironmentError, match="no_proxy") as excinfo:
        assert_sandbox_reached_directly(
            {
                "https_proxy": "http://127.0.0.1:7890",
                "no_proxy": "localhost,127.0.0.1",
                "NO_PROXY": ".sandbox.aliyuncs.com",
            }
        )
    message = str(excinfo.value)
    assert "no_proxy" in message and "NO_PROXY" in message
    assert "遮蔽" in message


def test_direct_egress_lowercase_covering_but_uppercase_not_also_rejects():
    # 反过来：小写覆盖、大写不覆盖，同样不能放行（生效的可能是大写那个）。
    with pytest.raises(TrialEnvironmentError, match="NO_PROXY"):
        assert_sandbox_reached_directly(
            {
                "https_proxy": "http://127.0.0.1:7890",
                "no_proxy": ".sandbox.aliyuncs.com",
                "NO_PROXY": "localhost",
            }
        )


def test_direct_egress_empty_lowercase_falls_back_to_uppercase():
    # 小写为空（或只有空白）时不参与判断，只看大写：大写覆盖就放行。
    assert_sandbox_reached_directly(
        {"https_proxy": "http://127.0.0.1:7890", "no_proxy": "  ", "NO_PROXY": ".sandbox.aliyuncs.com"}
    )
