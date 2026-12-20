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


# 常见的环境标识变量。只要其中任何一个的取值（不区分大小写）包含 "prod"，
# 就认为当前机器可能是生产机，试验必须拒绝执行。这是一层**反向**保护：
# 正向的试验标记（AF_TRIAL_PROVIDER_PROFILE=trial）证明"这里是试验环境"，
# 反向检查证明"这里至少不是生产机"——两层互相补位，防止有人在生产机上
# 忘了配试验标记却顺手把试验脚本跑起来。
PRODUCTION_ENV_HINT_VARS: tuple[str, ...] = (
    "AF_ENV",
    "APP_ENV",
    "DEPLOY_ENV",
    "ALPHAFROG_ENV",
    "SPRING_PROFILES_ACTIVE",
    "AF_TRIAL_PROVIDER_PROFILE",
)


def assert_not_production_environment(environ: dict | None = None) -> None:
    """反向守卫：任何环境变量的取值表明当前在生产机上就拒绝执行。

    检查 PRODUCTION_ENV_HINT_VARS 里的每个环境变量；任一取值（不区分大小写）
    包含 "prod"（例如 APP_ENV=production、SPRING_PROFILES_ACTIVE=prod,mysql）
    就抛 TrialEnvironmentError。取值为空视为未设置，不参与判断。

    注意与提供方的正向检查（AF_TRIAL_PROVIDER_PROFILE 必须等于 trial）分工：
    那条证明"试验标记在"，本条证明"生产标识不在"，两者独立、都要过。
    """
    env = os.environ if environ is None else environ
    for name in PRODUCTION_ENV_HINT_VARS:
        value = env.get(name, "").strip()
        if value and "prod" in value.lower():
            raise TrialEnvironmentError(f"检测到生产环境标识 {name}={value}，拒绝执行")


# 阿里云智能体沙箱（e2b 兼容接口）的接入点与沙箱域名后缀：`api.<地域>.sandbox.aliyuncs.com`
# 与 `<地域>.sandbox.aliyuncs.com`（2026-12-20 按官方文档与只读请求核实）。
SANDBOX_DOMAIN_SUFFIX = "sandbox.aliyuncs.com"

_PROXY_VARS = ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")


def assert_sandbox_reached_directly(environ: dict | None = None) -> None:
    """沙箱必须直连：配了代理却没把整个沙箱域名后缀排除在代理之外时拒绝执行。

    原因（测试机运维 2026-12-20 实测）：机器上若设了 http_proxy / https_proxy，
    请求会从代理的出口地址出去，而不是机器自己的公网地址；而试验钥匙的
    「来源地址允许名单」按机器公网地址配置，走代理就会被拒
    （403 source IP is not allowed by API key policy）。两种处理任选其一：
    清掉代理变量，或把 sandbox.aliyuncs.com 加进 NO_PROXY。

    注意必须排除**整个域名后缀** sandbox.aliyuncs.com，不能只写某个具体接入点
    （如 api.cn-beijing.sandbox.aliyuncs.com）：试验要连的不只是控制面接入点，
    执行命令与传文件还要连数据面域名 `<地域>.sandbox.aliyuncs.com` 和实例子
    域名，只排除控制面时数据面请求仍走代理、仍会被钥匙的来源地址允许名单拒绝。

    代理豁免变量有大小写两个写法（no_proxy 与 NO_PROXY）。两个同时非空时，
    请求库只会采用其中一个：标准库 urllib 与开发包底层的 httpx 都按环境变量的
    先后顺序取最后一个（2026-12-20 实测），实际生效的是哪一个取决于机器上的
    设置顺序，脚本无法预先知道。所以只要某个写法非空，就要求它也覆盖沙箱域名；
    错误消息点名没有覆盖的那个写法，让人两个都改。
    """
    env = os.environ if environ is None else environ
    active_proxy = next((name for name in _PROXY_VARS if env.get(name, "").strip()), None)
    if active_proxy is None:
        return
    candidates = _no_proxy_candidates(env)
    if candidates and all(_no_proxy_value_covers_sandbox(value) for _, value in candidates):
        return
    if not candidates:
        raise TrialEnvironmentError(
            f"检测到代理环境变量 {active_proxy}，但没有设置 no_proxy / NO_PROXY："
            "沙箱接入点必须直连（钥匙的来源地址允许名单按本机公网地址配置，走代理会被拒）。"
            f"请清掉代理变量，或把 .{SANDBOX_DOMAIN_SUFFIX} 加进 NO_PROXY"
        )
    lacking = [name for name, value in candidates if not _no_proxy_value_covers_sandbox(value)]
    raise TrialEnvironmentError(
        f"检测到代理环境变量 {active_proxy}，但 {'、'.join(lacking)} 未包含 {SANDBOX_DOMAIN_SUFFIX}："
        "沙箱接入点必须直连（钥匙的来源地址允许名单按本机公网地址配置，走代理会被拒）。"
        "no_proxy 与 NO_PROXY 同时存在时请求库只采用其中一个（小写 no_proxy 常常遮蔽大写 NO_PROXY），"
        f"所以每个非空的写法都要包含沙箱域名：请把 .{SANDBOX_DOMAIN_SUFFIX} 加进 {'、'.join(lacking)}，或清掉代理变量"
    )


def _no_proxy_candidates(env: dict) -> list[tuple[str, str]]:
    """返回当前非空的代理豁免变量 [(变量名, 取值)]，小写在前。"""
    candidates: list[tuple[str, str]] = []
    for name in ("no_proxy", "NO_PROXY"):
        value = env.get(name, "").strip()
        if value:
            candidates.append((name, value))
    return candidates


def _no_proxy_value_covers_sandbox(value: str) -> bool:
    """判断一条代理豁免变量的取值（逗号分隔的多项）里是否有任何一项覆盖整个沙箱域名后缀。"""
    return any(_no_proxy_entry_covers_sandbox(item.strip().lstrip(".").lower()) for item in value.split(","))


def _no_proxy_entry_covers_sandbox(entry: str) -> bool:
    """判断 NO_PROXY 的一条是否覆盖**整个**沙箱域名后缀。

    只接受三种：`*`（全排除）、等于 sandbox.aliyuncs.com、或比它更宽的后缀
    （如 aliyuncs.com）。比它更具体的条目（如 api.cn-beijing.sandbox.aliyuncs.com，
    只排除了控制面接入点）不算覆盖——数据面域名 `<地域>.sandbox.aliyuncs.com`
    与实例子域名不在那条记录的覆盖范围内，请求仍会走代理被钥匙拒绝。
    """
    if not entry:
        return False
    if entry == "*":
        return True
    if entry == SANDBOX_DOMAIN_SUFFIX:
        return True
    # 比后缀更宽的条目（后缀是它的子域名）同样放行。
    return SANDBOX_DOMAIN_SUFFIX.endswith("." + entry)


def resolve_output_dir(output_dir: str) -> Path:
    """校验并解析试验输出目录；通过则返回解析后的绝对路径（不创建目录）。

    依次检查（任何一条不满足都抛 TrialEnvironmentError，什么都不写）：
    1. 环境变量 AF_TRIAL_RESULTS_ROOT 必须已设置——它是本次试验允许写入的
       唯一根目录，必须在仓库之外（推荐 /var/tmp/alphafrog-sandbox-trials/results/）；
    2. 输出目录必须落在结果根目录之内；
    3. 输出目录（含其所有上级）不得在任何 Git 工作树里——否则试验输出会
       污染 Docker 构建上下文；
    4. 目录若已存在且**非空**，一律拒绝覆盖（错误消息列出目录里已有的条目名）。
       只看 report.json / *.jsonl 这类"看起来像结果"的文件是不够的：运行在
       测量阶段中断时，目录里可能只有 header.json（样本和报告还没生成），对
       同一目录再跑一次会静默覆盖上一次的运行头记录。所以只要目录里有任何
       条目就拦下——新一次运行应换新目录，保证每次运行的记录互不混杂。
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
        existing_entries = sorted(child.name for child in output.iterdir())
        if existing_entries:
            raise TrialEnvironmentError(
                "输出目录已存在且非空（已有条目：" + "、".join(existing_entries)
                + "），拒绝覆盖：新一次运行请换新目录，保证每次运行的记录互不混杂"
            )

    return output
