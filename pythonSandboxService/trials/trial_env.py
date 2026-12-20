"""试验环境守卫：确认标记、结果根目录、防污染检查。

pythonSandboxService/ 整个目录是 Docker 构建上下文，构建时会把上下文里的
内容发给守护进程。试验如果把输出写进仓库，轻则让构建上下文膨胀，重则把
试验数据打进生产镜像。所以这一层的职责是在任何写入发生之前把不合规的
输出目录挡下来：不在结果根目录内、在代码仓库里、已有旧试验记录——三种
情况都直接拒绝执行，消息固定中文。
"""

from __future__ import annotations

import os
from pathlib import Path

from trials.errors import TrialEnvironmentError


def inside_git_worktree(path: Path) -> bool:
    """判断 path（含其自身）向上走到文件系统根的路上是否出现 .git 条目。

    .git 可能是目录（常规仓库）也可能是文件（git worktree / 子模块），所以
    只判断"存在"，不判断类型。结果根目录若建在仓库里，试验输出就等于进了
    构建上下文，必须在写入前拦住。
    """
    current = Path(path).resolve()
    for candidate in [current, *current.parents]:
        if (candidate / ".git").exists():
            return True
    return False


def assert_trial_only(confirm_flag: bool) -> None:
    """要求命令行显式带上 --confirm-trial-only 才允许执行试验动作。

    试验会对厂商账号做真实操作（建沙箱、跑流量、产生费用），属于"容易误触"
    的动作；没有确认标记就一律拒绝，防止脚本被随手跑进生产环境。
    """
    if not confirm_flag:
        raise TrialEnvironmentError("未提供 --confirm-trial-only，拒绝执行")


# 阿里云智能体沙箱（e2b 兼容接口）的接入点与沙箱域名后缀：`api.<地域>.sandbox.aliyuncs.com`
# 与 `<地域>.sandbox.aliyuncs.com`（2026-12-20 按官方文档与只读请求核实）。
SANDBOX_DOMAIN_SUFFIX = "sandbox.aliyuncs.com"

_PROXY_VARS = ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")


def assert_sandbox_reached_directly(environ: dict | None = None) -> None:
    """沙箱接入点必须直连：配了代理却没把沙箱域名排除在代理之外时拒绝执行。

    原因（测试机运维 2026-12-20 实测）：机器上若设了 http_proxy / https_proxy，
    请求会从代理的出口地址出去，而不是机器自己的公网地址；而试验钥匙的
    「来源地址允许名单」按机器公网地址配置，走代理就会被拒
    （403 source IP is not allowed by API key policy）。两种处理任选其一：
    清掉代理变量，或把 sandbox.aliyuncs.com 加进 NO_PROXY。
    """
    env = os.environ if environ is None else environ
    active_proxy = next((name for name in _PROXY_VARS if env.get(name, "").strip()), None)
    if active_proxy is None:
        return
    no_proxy_values = [env.get("no_proxy", ""), env.get("NO_PROXY", "")]
    for value in no_proxy_values:
        for item in value.split(","):
            entry = item.strip().lstrip(".").lower()
            if _no_proxy_entry_covers_sandbox(entry):
                return
    raise TrialEnvironmentError(
        f"检测到代理环境变量 {active_proxy}，但 NO_PROXY 未包含 {SANDBOX_DOMAIN_SUFFIX}："
        "沙箱接入点必须直连（钥匙的来源地址允许名单按本机公网地址配置，走代理会被拒）。"
        f"请清掉代理变量，或把 .{SANDBOX_DOMAIN_SUFFIX} 加进 NO_PROXY"
    )


def _no_proxy_entry_covers_sandbox(entry: str) -> bool:
    """判断 NO_PROXY 的一条是否覆盖沙箱接入点：`*`、等于后缀、比后缀更宽
    （如 aliyuncs.com）、或比后缀更具体（如 api.cn-beijing.sandbox.aliyuncs.com）都算。"""
    if not entry:
        return False
    if entry == "*":
        return True
    if entry == SANDBOX_DOMAIN_SUFFIX:
        return True
    if SANDBOX_DOMAIN_SUFFIX.endswith("." + entry):
        return True
    return entry.endswith("." + SANDBOX_DOMAIN_SUFFIX)


def resolve_output_dir(output_dir: str) -> Path:
    """校验并解析试验输出目录；通过则返回解析后的绝对路径（不创建目录）。

    依次检查（任何一条不满足都抛 TrialEnvironmentError，什么都不写）：
    1. 环境变量 AF_TRIAL_RESULTS_ROOT 必须已设置——它是本次试验允许写入的
       唯一根目录，必须在仓库之外（推荐 /var/tmp/alphafrog-sandbox-trials/results/）；
    2. 输出目录必须落在结果根目录之内；
    3. 输出目录（含其所有上级）不得在任何 Git 工作树里——否则试验输出会
       污染 Docker 构建上下文；
    4. 目录若已存在且里面已有 report.json 或任何 *.jsonl，视为旧试验记录，
       拒绝覆盖（新一次运行应换新目录，保证每次运行的记录互不混杂）。
    """
    results_root = os.environ.get("AF_TRIAL_RESULTS_ROOT", "").strip()
    if not results_root:
        raise TrialEnvironmentError("未设置 AF_TRIAL_RESULTS_ROOT，拒绝执行")

    root = Path(results_root).expanduser().resolve()
    output = Path(output_dir).expanduser().resolve()

    if not output.is_relative_to(root):
        raise TrialEnvironmentError("输出目录不在试验结果根目录内，拒绝执行")

    if inside_git_worktree(output):
        raise TrialEnvironmentError("输出目录位于代码仓库内，会污染构建上下文，拒绝执行")

    if output.exists():
        if (output / "report.json").exists():
            raise TrialEnvironmentError("输出目录已有试验记录，拒绝覆盖")
        if any(output.glob("*.jsonl")):
            raise TrialEnvironmentError("输出目录已有试验记录，拒绝覆盖")

    return output
