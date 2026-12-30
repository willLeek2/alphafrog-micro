"""阿里云沙箱执行器：与 ``sandbox_runner.run_in_sandbox`` 同形的云端版本。

一次任务的完整过程（与本地 Docker 的差异都在这一个文件里）：

1. 创建云沙箱之前先复核一次输入体积（允许名单显式指定的任务在创建接口处不拦截，
   超限在这里以任务失败结束，不创建沙箱）；
2. ``Sandbox.create`` 创建沙箱，拿到 ``sandbox_id`` 后立即回调 ``on_sandbox_created``
   让任务表先记下编号——后面无论成功、超时还是异常，都能在任务表里查到沙箱；
3. 以 root 初始化：确认非特权执行用户、建目录、上传平台脚本（两层结构，与本地
   运行镜像一致）、对 ``/sandbox`` 统一赋权，然后把平台脚本目录改成 root 只读；
   解释器以执行用户身份探测（避免命中 root 私有目录下的 Python）；
4. 工作区上行同步：宿主机目录里的常规文件（按 ``archive_pack._is_excluded`` 过滤、
   跳过符号链接）逐个上传到云沙箱的 ``/sandbox/workspace``，完成后再对 ``/sandbox``
   整体赋权一次，让上传的文件都能被执行用户改动；
5. 以执行用户身份做写入探测、写运行环境文件，再复用 ``run_in_open_session``
   ——它是传输无关的，只通过 ``session`` 交互；
6. 工作区下行同步：包装器自身正常退出（含用户脚本非零退出）才同步；主动取消、
   超时、包装器崩溃都跳过同步，保留宿主机执行前的状态；上传途中被取消时云沙箱里
   只有半截工作区，同样不运行脚本、不同步回来，直接按已取消收尾；
7. ``finally`` 里销毁沙箱。

下行同步的四个硬规则：
- 云端只收集常规文件、只递归真实目录：符号链接与管道、套接字、设备文件跳过，
  相对路径含 ``..`` 的条目拒绝，遍历步数不超过归档条目上限；
- 先在同盘暂存目录里校验完整、再应用回宿主机目录；暂存目录名不以 ``ws-restore-``
  开头（服务启动时会清理那种名字的目录）；
- 应用顺序是「先删云端已没有的旧文件，再为同名新内容腾出位置，再写新内容，最后
  删除变空的子目录」，删除只作用于过滤范围内的条目；腾位置时逐级清掉祖先上的
  旧软链接与非目录条目，真实目录只清空过滤范围内的内容，里面还有受保护文件就
  拒绝覆盖（绝不整树删除）；
- 落盘后规范属主为 ``10000:10001``（本地任务容器的用户），目录 0755、文件 0644，
  这一步放在 ``finally`` 里；用户脚本退出码为 0 但云端工作区超出单文件、总体积或
  条目数上限时抛出异常，任务记为 FAILED，不静默丢文件。
"""

from __future__ import annotations

import csv
import io
import logging
import os
import shlex
import time
import uuid
from pathlib import Path, PurePosixPath
from typing import Any, Callable, Dict, List, Optional, Tuple

from ..archive_pack import _inside, _is_excluded, _normalize_ownership
from ..cloud.session import CloudSession, CommandOutput
from ..cloud.settings import CHILD_GID, CHILD_UID, CloudSettings, parse_aliyun_image_ref
from ..models import SandboxResourceUsage
from ..providers.aliyun import AliyunSandboxClient, CloudSandboxError
from ..runtime_environment import (
    ExecutionEnvironment,
    _canonical_bytes,
    _sha256_hex_digest,
    write_runtime_environment_to_container,
)
from ..sandbox_runner import (
    MANIFEST_NONE_MARKER,
    RUNTIME_ENVIRONMENT_FILE_NAME,
    SANDBOX_PLATFORM_DIR,
    _resolve_dataset_dir,
    _verify_persistent_workspace_writable,
    run_in_open_session,
    task_control_root,
)
from ..security.containers import WorkspaceMount

logger = logging.getLogger(__name__)

# 沙箱存活上限 = 任务超时 + 这段余量；任务结束后执行器会主动销毁，这个上限只是保险。
SANDBOX_LIFETIME_MARGIN_SECONDS = 120

# 云端工作区根目录，与本地持久工作区的容器内挂载点一致。
CLOUD_WORKSPACE_PATH = "/sandbox/workspace"

PLATFORM_TOP_LEVEL_FILES = ("af_dataset_loader.py", "dataset_manifest.py", "af_backtest_ledger.py")
PLATFORM_APP_FILES = (
    "__init__.py",
    "output_capture.py",
    "bounded_exec_wrapper.py",
    "capture_reader.py",
    "payload_contract.py",
)
FINANCE_PACKAGE_DIR = Path("runtime/src/alphafrog_finance")

# 暂存目录名的前缀。不能以 ``ws-restore-`` 开头：服务启动时会清理那种名字的目录。
STAGING_PREFIX = "cloud-sync-"

# 云沙箱里非特权执行用户的默认名字；编号固定为 CHILD_UID / CHILD_GID。
DEFAULT_CHILD_USER_NAME = "alphafrog-sandbox"

# 远端 ``mkdir -p`` 每批最多带这么多目录：全部拼进一条命令会撞上 Linux 单参数
# 长度上限（128 KiB）。
MKDIR_BATCH_SIZE = 200


# 超限错误消息的固定前缀：任务终态的 error / stderr 里按它检索。
INPUT_TOO_LARGE_PREFIX = "INPUT_TOO_LARGE_FOR_CLOUD"


class InputTooLargeForCloudError(ValueError):
    """上传前的体积或条目数预检不通过；消息固定以 ``INPUT_TOO_LARGE_FOR_CLOUD: `` 开头。"""

    def __init__(self, message: str) -> None:
        super().__init__(f"{INPUT_TOO_LARGE_PREFIX}: {message}")


class CloudWorkspaceTooLargeError(RuntimeError):
    """下行同步时云端工作区超过上限，任务应记为 FAILED。"""


# ----------------------------------------------------------------------
# hooks for run_in_open_session (replace the Docker-only probes)
# ----------------------------------------------------------------------
def collect_cloud_environment(image_ref: str) -> ExecutionEnvironment:
    """云端的环境快照：镜像摘要用 ``aliyun:<地域>:<模板>``，平台事实按未知上报。

    启动期只核对过本地 Docker 镜像的标签，没有核对过云端模板，所以库摘要与
    接口清单留空、``inventory_complete`` 为 False；``environment_id`` 仍然由这份
    快照算出，金融模块的 ``report()`` 只需要它非空。
    """
    snapshot = {"image_digest": image_ref, "library_set_digest": "", "package_apis": []}
    return ExecutionEnvironment(
        environment_id=_sha256_hex_digest(_canonical_bytes(snapshot)),
        image_digest=image_ref,
        library_set_digest="",
        package_apis=[],
        inventory_complete=False,
    )


def cloud_sampler_factory(container_id: str) -> Callable[[], Tuple[int, int]]:
    """云沙箱没有 Docker 采样器。在工厂里直接抛错：采集器的 ``start()`` 据此立刻
    返回、不启动空转线程，并把用量记为「缺失」而不是假数据。"""
    raise NotImplementedError("cloud sandboxes have no Docker usage sampler")


def never_oom_killed(container_id: str) -> bool:
    """云端没有 Docker 的 OOM 标记可查。"""
    return False


# ----------------------------------------------------------------------
# platform scripts
# ----------------------------------------------------------------------
def service_root() -> Path:
    """服务代码根目录（``app/`` 的上一级）；服务镜像里是 ``/app``。"""
    return Path(__file__).resolve().parent.parent.parent


def platform_upload_plan(root: Path) -> List[Tuple[Path, str]]:
    """(本地源文件, 云端目标文件) 列表，目标布局与 Dockerfile.runtime 一致。"""
    app_dir = root / "app"
    plan: List[Tuple[Path, str]] = []
    for name in PLATFORM_TOP_LEVEL_FILES:
        plan.append((app_dir / name, f"{SANDBOX_PLATFORM_DIR}/{name}"))
    for name in PLATFORM_APP_FILES:
        plan.append((app_dir / name, f"{SANDBOX_PLATFORM_DIR}/app/{name}"))
    finance_dir = root / FINANCE_PACKAGE_DIR
    for source in sorted(finance_dir.rglob("*.py")):
        if "__pycache__" in source.parts:
            continue
        relative = source.relative_to(finance_dir).as_posix()
        plan.append((source, f"{SANDBOX_PLATFORM_DIR}/alphafrog_finance/{relative}"))
    return plan


# ----------------------------------------------------------------------
# init
# ----------------------------------------------------------------------
def _exec_checked(session: CloudSession, argv: List[str], what: str) -> None:
    output = session.execute_command(shlex.join(argv))
    if output.exit_code != 0:
        raise CloudSandboxError(
            f"cloud step {what!r} failed in sandbox {session.sandbox_id}: "
            f"exit_code={output.exit_code} stderr={(output.stderr or '')[:512]!r}"
        )


def _exec_as(session: CloudSession, user: str, argv: List[str], *, cwd: Optional[str] = None) -> CommandOutput:
    """以指定用户执行一条命令并返回输出；非零退出由调用方判断。

    ``cwd`` 为空时不指定工作目录，由服务端决定默认值。
    """
    previous = session.command_user
    session.command_user = user
    try:
        return session.execute_command(shlex.join(argv), workdir=cwd)
    finally:
        session.command_user = previous


def _exec_as_root(session: CloudSession, argv: List[str], *, cwd: Optional[str] = None) -> CommandOutput:
    return _exec_as(session, "root", argv, cwd=cwd)


def _exec_root_checked(session: CloudSession, argv: List[str], what: str, *, cwd: Optional[str] = None) -> None:
    output = _exec_as_root(session, argv, cwd=cwd)
    if output.exit_code != 0:
        raise CloudSandboxError(
            f"cloud step {what!r} failed in sandbox {session.sandbox_id}: "
            f"exit_code={output.exit_code} stderr={(output.stderr or '')[:512]!r}"
        )


def _name_taken(session: CloudSession, kind: str, name: str) -> bool:
    """沙箱的系统用户库里是否已经有这个名字的组（``group``）或用户（``passwd``）。"""
    return _exec_as_root(session, ["getent", kind, name]).exit_code == 0


def parse_child_user(spec: str | None) -> Tuple[str, int, int]:
    """把 ``AF_SANDBOX_CHILD_USER`` 的写法统一成（默认用户名, uid, gid）。

    与 ``config.reject_root_container_user`` 接受同一套写法：用户名、纯数字编号、
    ``uid:gid``，以及冒号两侧各自为名称或数字的组合。数字的一侧取编号，名称的
    一侧作为新建用户（或组）时候选名字，缺的编号用 ``CHILD_UID`` / ``CHILD_GID``；
    编号才是与本地运行镜像对齐的关键，名字只在没有同编号用户时用来新建。
    """
    text = (spec or "").strip()
    if not text:
        return DEFAULT_CHILD_USER_NAME, CHILD_UID, CHILD_GID
    left, sep, right = text.partition(":")
    left, right = left.strip(), right.strip()
    if not sep:
        if left.isdigit():
            return DEFAULT_CHILD_USER_NAME, int(left), CHILD_GID
        return left, CHILD_UID, CHILD_GID
    user_name = DEFAULT_CHILD_USER_NAME if left.isdigit() else left
    uid = int(left) if left.isdigit() else CHILD_UID
    gid = int(right) if right.isdigit() else CHILD_GID
    return user_name, uid, gid


def init_cloud_sandbox(client: AliyunSandboxClient, session: CloudSession, *, child_user: str, config) -> Dict[str, Any]:
    """以 root 完成初始化；返回各步耗时（毫秒）、解析出的执行用户名与解释器。

    执行用户按编号幂等创建：先按编号查组、查用户，存在就复用（并保证主组正确、
    家目录对齐到 /sandbox），不存在才新建；官方预热模板没有预建这个用户。
    候选名字已被其他编号占用时改用「默认名-编号」。所有拼接都经过 ``shlex``。
    """
    workdir = config.workdir.rstrip("/")
    default_name, uid, gid = parse_child_user(child_user)
    timings: Dict[str, int] = {}
    t0 = time.monotonic()
    # 0. 工作目录根本身：命令不指定工作目录时，服务端会先切到 /sandbox 再执行，
    #    而官方预热模板里没有这个目录，第一条命令就会以「工作目录不存在」失败。
    #    所以第一条命令固定以根目录为工作目录，先把它建出来。
    _exec_root_checked(session, ["mkdir", "-p", workdir], "mkdir-workdir", cwd="/")
    # 1. 组：按编号查，不存在就建；候选组名已被其他编号的组占用时改用带编号的名字。
    if _exec_as_root(session, ["getent", "group", str(gid)]).exit_code != 0:
        group_name = default_name if not _name_taken(session, "group", default_name) else f"{DEFAULT_CHILD_USER_NAME}-{gid}"
        _exec_root_checked(session, ["groupadd", "-g", str(gid), group_name], "groupadd")
    # 2. 用户：按编号查，已存在就复用其用户名、保证主组、把家目录对齐到 /sandbox；
    #    不存在就新建，家目录放在 /sandbox（与本地运行镜像一致），否则 pip --user
    #    与绘图库写缓存时没有可写的家目录。
    existing = _exec_as_root(session, ["getent", "passwd", str(uid)])
    fields = existing.stdout.strip().split(":") if existing.exit_code == 0 and existing.stdout.strip() else []
    if fields:
        user_name = fields[0].strip()
        _exec_root_checked(
            session,
            ["sh", "-c", f'test "$(id -g {shlex.quote(user_name)})" = {gid} || usermod -g {gid} {shlex.quote(user_name)}'],
            "usermod",
        )
        if len(fields) < 6 or fields[5].strip() != workdir:
            _exec_root_checked(session, ["usermod", "-d", workdir, user_name], "usermod-home")
    else:
        user_name = default_name if not _name_taken(session, "passwd", default_name) else f"{DEFAULT_CHILD_USER_NAME}-{uid}"
        _exec_root_checked(
            session,
            ["useradd", "-u", str(uid), "-g", str(gid), "-d", workdir, "-M", "-s", "/sbin/nologin", user_name],
            "useradd",
        )
    _exec_root_checked(
        session,
        ["sh", "-c", f'test "$(id -u {shlex.quote(user_name)})" = {uid} && test "$(id -g {shlex.quote(user_name)})" = {gid}'],
        "user-identity",
    )
    # 3. 解释器：以执行用户身份探测（避免命中 root 私有目录下的 Python），
    #    包装器与 pip 用同一个绝对路径。
    probe = _exec_as(session, user_name, ["sh", "-c", "command -v python3 || command -v python"])
    interpreter = probe.stdout.strip().splitlines()[-1].strip() if probe.stdout.strip() else ""
    if probe.exit_code != 0 or not interpreter.startswith("/"):
        raise CloudSandboxError(f"no python interpreter found in sandbox {session.sandbox_id}")
    session.probed_python_executable = interpreter
    # 4. 目录：任务控制根、任务工作区根、工作区、输入目录、平台脚本两层目录。
    _exec_root_checked(
        session,
        [
            "mkdir",
            "-p",
            task_control_root(),
            config.workspace_root,
            CLOUD_WORKSPACE_PATH,
            f"{workdir}/input",
            f"{SANDBOX_PLATFORM_DIR}/app",
            f"{SANDBOX_PLATFORM_DIR}/alphafrog_finance",
        ],
        "mkdir",
    )
    timings["init_dirs_ms"] = int((time.monotonic() - t0) * 1000)
    # 5. 平台脚本（root 身份上传，下一步统一赋权后再收紧为只读）。
    t1 = time.monotonic()
    for source, target in platform_upload_plan(service_root()):
        client.write_file(session.handle, target, source.read_bytes(), user="root")
    timings["init_platform_ms"] = int((time.monotonic() - t1) * 1000)
    # 6. /sandbox 整体交给执行用户；平台脚本目录改为 root 所有、只读。
    _exec_root_checked(session, ["chown", "-R", f"{uid}:{gid}", workdir], "chown-sandbox")
    _exec_root_checked(
        session,
        ["sh", "-c", f"chown -R root:root {SANDBOX_PLATFORM_DIR} && chmod -R u=rwX,go=rX {SANDBOX_PLATFORM_DIR}"],
        "platform-readonly",
    )
    timings["init_total_ms"] = int((time.monotonic() - t0) * 1000)
    return {"timings": timings, "user": user_name, "uid": uid, "gid": gid, "python": interpreter}


# ----------------------------------------------------------------------
# input measurement (shared with backend_policy)
# ----------------------------------------------------------------------
def dataset_source_paths(config, dataset_ids: List[str] | None, paths_dataset_csv: str | None) -> List[Path]:
    """宿主机上本次要上传的数据集文件。

    有 ``paths_dataset.csv`` 时取第 4 列 ``source_path`` 非空且不是 NONE 标记的行
    （与运行时拷贝逻辑相同的输入）；没有 CSV 时按旧方式展开 ``dataset_ids`` 目录
    （清单数据集先展开成成员数据集，避免漏算大成员的体积）。
    """
    paths: List[Path] = []
    if (paths_dataset_csv or "").strip():
        for row in csv.reader(io.StringIO(paths_dataset_csv)):
            if not row or row[0].strip() == "agent_run_dataset_id" or len(row) < 4:
                continue
            sandbox_path = row[1].strip()
            source_path = row[3].strip()
            if sandbox_path == MANIFEST_NONE_MARKER or not source_path:
                continue
            paths.append(Path(source_path))
        return paths
    for dataset_id in _expanded_dataset_ids(config, dataset_ids):
        try:
            dataset_dir = _resolve_dataset_dir(config, dataset_id)
        except (ValueError, FileNotFoundError):
            # 运行时会用同一条报错让任务失败；预检只统计能找到的文件。
            continue
        paths.extend(p for p in sorted(dataset_dir.rglob("*")) if p.is_file() and not p.is_symlink())
    return paths


def _expanded_dataset_ids(config, dataset_ids: List[str] | None) -> List[str]:
    """清单数据集展开为成员数据集编号；展开失败时退回原始编号。

    成员目录或文件缺失不在这里报错（运行时会用同一条报错让任务失败），能展开
    多少就统计多少；清单自身的目录与展开出的成员都算进来。
    """
    cleaned = [str(item).strip() for item in (dataset_ids or []) if str(item).strip()]
    if not cleaned:
        return []
    try:
        from ..dataset_manifest import expand_dataset_ids

        expanded = expand_dataset_ids(config.data_dir, cleaned, fail_fast_on_missing_ready=False)
        ids = list(expanded.manifest_ids) + list(expanded.atomic_ids)
    except Exception:  # 预检不能因为清单问题失败：运行时会报同一条错误
        ids = cleaned
    return ids or cleaned


# ----------------------------------------------------------------------
# workspace upload
# ----------------------------------------------------------------------
def scan_workspace(host_dir: Path) -> List[Tuple[Path, str]]:
    """常规文件 (本地绝对文件, 相对 POSIX 文件名) 列表，应用与归档相同的排除规则。"""
    files: List[Tuple[Path, str]] = []
    for dirpath, dirnames, filenames in os.walk(host_dir, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if not _is_excluded(d))
        current = Path(dirpath)
        for name in sorted(filenames):
            if _is_excluded(name):
                continue
            full = current / name
            if full.is_symlink() or not full.is_file():
                continue
            files.append((full, full.relative_to(host_dir).as_posix()))
    return files


def scan_workspace_dirs(host_dir: Path) -> List[str]:
    """过滤范围内的子目录（相对 POSIX 名），用于在云端建出同样的目录骨架。"""
    dirs: List[str] = []
    for dirpath, dirnames, _ in os.walk(host_dir, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if not _is_excluded(d))
        current = Path(dirpath)
        for name in dirnames:
            candidate = current / name
            if not candidate.is_symlink():
                dirs.append(candidate.relative_to(host_dir).as_posix())
    return sorted(dirs)


def check_upload_budget(files: List[Tuple[Path, str]], *, max_file_bytes: int, max_total_bytes: int, max_entries: int) -> int:
    """Raise :class:`InputTooLargeForCloudError` when any of the three limits is exceeded."""
    if len(files) > max_entries:
        raise InputTooLargeForCloudError(f"workspace has {len(files)} files, limit {max_entries}")
    total = 0
    for full, relative in files:
        size = full.stat().st_size
        if size > max_file_bytes:
            raise InputTooLargeForCloudError(f"file {relative} is {size} bytes, limit {max_file_bytes}")
        total += size
    if total > max_total_bytes:
        raise InputTooLargeForCloudError(f"workspace totals {total} bytes, limit {max_total_bytes}")
    return total


def check_dataset_budget(config, dataset_ids: List[str] | None, paths_dataset_csv: str | None, *, max_file_bytes: int) -> None:
    """单个数据集文件不得超过上限（数据集经同一条文件接口上传）。"""
    for path in dataset_source_paths(config, dataset_ids, paths_dataset_csv):
        try:
            size = path.stat().st_size
        except OSError:
            continue
        if size > max_file_bytes:
            raise InputTooLargeForCloudError(f"dataset file {path.name} is {size} bytes, limit {max_file_bytes}")


def upload_workspace(
    client: AliyunSandboxClient,
    session: CloudSession,
    host_dir: str,
    *,
    max_file_bytes: int,
    max_total_bytes: int,
    max_entries: int,
    cancel_requested: Callable[[], bool] | None = None,
) -> Dict[str, Any]:
    """把宿主机工作区目录上传到云沙箱的 ``/sandbox/workspace``。

    上传过程中收到取消请求就停止上传，并返回 ``upload_stopped_by_cancel=True``：
    这时云沙箱里只有半截工作区，调用方不能再运行脚本，也不能把云端内容同步
    回来（否则宿主机上没传上去的文件会被当成「云端已删」而删除）。
    ``uploaded_bytes`` 只统计真正写进云端的字节数。
    """
    root = Path(host_dir)
    files = scan_workspace(root)
    check_upload_budget(files, max_file_bytes=max_file_bytes, max_total_bytes=max_total_bytes, max_entries=max_entries)
    remote_dirs = [f"{CLOUD_WORKSPACE_PATH}/{relative}" for relative in scan_workspace_dirs(root)]
    for start in range(0, len(remote_dirs), MKDIR_BATCH_SIZE):
        batch = remote_dirs[start:start + MKDIR_BATCH_SIZE]
        _exec_checked(session, ["mkdir", "-p", *batch], "workspace-mkdir")
    uploaded = 0
    uploaded_bytes = 0
    stopped_by_cancel = False
    for full, relative in files:
        if cancel_requested is not None and cancel_requested():
            logger.info(
                "CLOUD_WORKSPACE_UPLOAD_STOPPED_BY_CANCEL sandbox_id=%s uploaded=%s total=%s",
                session.sandbox_id, uploaded, len(files),
            )
            stopped_by_cancel = True
            break
        payload = full.read_bytes()
        client.write_file(session.handle, f"{CLOUD_WORKSPACE_PATH}/{relative}", payload, user=session.command_user)
        uploaded += 1
        uploaded_bytes += len(payload)
    return {
        "uploaded_files": uploaded,
        "uploaded_bytes": uploaded_bytes,
        "upload_stopped_by_cancel": stopped_by_cancel,
    }


# ----------------------------------------------------------------------
# workspace download
# ----------------------------------------------------------------------
def _relative_under(root: str, path: str) -> str:
    """云端条目相对工作区根目录的 POSIX 名；越界（含 ``..`` 或不在根目录下）直接拒绝。"""
    try:
        relative = PurePosixPath(path).relative_to(root)
    except ValueError as error:
        raise CloudSandboxError(f"cloud entry {path!r} is outside workspace root {root!r}") from error
    if not relative.parts or any(part in ("..", "") for part in relative.parts):
        raise CloudSandboxError(f"cloud entry {path!r} escapes workspace root {root!r}")
    return relative.as_posix()


def list_remote_files(
    client: AliyunSandboxClient,
    session: CloudSession,
    root: str,
    *,
    max_entries: int,
) -> List[Tuple[str, int]]:
    """递归列出云端目录下的常规文件 (相对 POSIX 文件名, 字节数)，应用同样的排除规则。

    只有真实目录才递归、只有常规文件才收集；符号链接与特殊文件跳过（符号链接
    可能指向沙箱外部，也可能是循环链接）；遍历步数受 ``max_entries`` 限制。
    """
    result: List[Tuple[str, int]] = []
    stack = [root]
    steps = 0
    while stack:
        current = stack.pop()
        for entry in client.list_dir(session.handle, current, user=session.command_user):
            steps += 1
            if steps > max_entries:
                raise CloudWorkspaceTooLargeError(f"cloud workspace has more than {max_entries} entries")
            if _is_excluded(entry.name):
                continue
            relative = _relative_under(root, entry.path)
            if entry.is_dir:
                stack.append(entry.path)
            elif entry.is_regular_file:
                result.append((relative, entry.size))
            else:
                logger.info("CLOUD_WORKSPACE_ENTRY_SKIPPED sandbox_id=%s path=%s", session.sandbox_id, entry.path)
    return sorted(result)


def _plain_relative(relative: str) -> PurePosixPath:
    """纯词法校验：相对路径，没有空段、``.`` 与 ``..``。"""
    pure = PurePosixPath(relative)
    if pure.is_absolute() or not pure.parts or any(part in ("", ".", "..") for part in pure.parts):
        raise CloudSandboxError(f"refusing to write {relative!r}: not a plain relative path")
    return pure


def _safe_target(base: Path, relative: str) -> Path:
    """``base / relative``，拒绝 ``..`` 与绝对路径，并要求解析后的父目录仍在 ``base`` 内。"""
    pure = _plain_relative(relative)
    target = base.joinpath(*pure.parts)
    if not _inside(base.resolve(), target.parent.resolve()):
        raise CloudSandboxError(f"refusing to write {relative!r}: resolves outside {base}")
    return target


def _unlink_if_not_plain_path(path: Path) -> None:
    """软链接，以及既不是常规文件也不是目录的条目（管道、套接字、设备文件）先删掉。

    删除的是软链接本身，不跟随到它指向的位置。
    """
    if path.is_symlink() or (os.path.lexists(path) and not path.is_file() and not path.is_dir()):
        path.unlink()


def _empty_directory(root: Path, directory: Path) -> None:
    """清空并删除一个真实目录，只动过滤范围内的内容。

    受排除规则保护的本地文件（``.env``、``tmp/``、``*.log`` 等）不碰；因此目录
    仍然非空时抛错拒绝覆盖，绝不整树删除。
    """
    for dirpath, dirnames, filenames in os.walk(directory, topdown=False):
        current = Path(dirpath)
        if current.is_symlink() or not _in_scope(root, current.relative_to(root).as_posix()):
            continue
        for name in list(dirnames) + list(filenames):
            candidate = current / name
            if not _is_excluded(name):
                _unlink_if_not_plain_path(candidate)
        if current != directory:
            try:
                current.rmdir()
            except OSError:
                pass
    try:
        directory.rmdir()
    except OSError as error:
        raise CloudSandboxError(
            f"refusing to replace directory {directory} with a file: protected local files remain inside"
        ) from error


def _clear_conflicts(root: Path, relative: str) -> Path:
    """为云端文件 ``relative`` 腾出宿主机上的落盘位置，返回目标文件位置。

    自顶向下先清掉每一级祖先上的软链接与非目录条目（普通文件、管道等），再
    处理目标本身：软链接或特殊文件直接删除；真实目录只清理过滤范围内的内容
    并删除空目录，里面还有受保护文件时拒绝覆盖。全部按词法拼接逐级处理，
    清理完才做解析校验——先解析会顺着旧软链接算到工作区外面或别的子目录里。
    """
    pure = _plain_relative(relative)
    ancestor = root
    for part in pure.parts[:-1]:
        ancestor = ancestor / part
        _unlink_if_not_plain_path(ancestor)
    target = ancestor / pure.parts[-1]
    _unlink_if_not_plain_path(target)
    if target.is_dir():
        _empty_directory(root, target)
    return _safe_target(root, relative)


def _remove_tree(root: Path) -> None:
    """删除整棵目录树（含根目录）；只用于宿主机上的暂存目录，删除失败只记日志。"""
    try:
        for dirpath, dirnames, filenames in os.walk(root, topdown=False):
            for name in filenames:
                (Path(dirpath) / name).unlink(missing_ok=True)
            for name in dirnames:
                (Path(dirpath) / name).rmdir()
        root.rmdir()
    except OSError as exc:
        logger.warning("CLOUD_SYNC_STAGING_REMOVE_FAILED path=%s error=%s", root, exc)


def _in_scope(root: Path, relative_to_root: str) -> bool:
    return not any(_is_excluded(part) for part in PurePosixPath(relative_to_root).parts)


def download_workspace(
    client: AliyunSandboxClient,
    session: CloudSession,
    host_dir: str,
    *,
    max_file_bytes: int,
    max_total_bytes: int,
    max_entries: int,
) -> Dict[str, int]:
    """把云端工作区镜像回宿主机目录；返回统计。

    先在暂存目录里下载并校验全部文件，任何一个上限超出都在触碰宿主机目录之前
    抛出；校验通过后按「删旧文件 → 腾出位置 → 写新内容 → 删空目录」的顺序
    应用回宿主机目录，最后规范属主、删除暂存目录。
    """
    root = Path(host_dir)
    remote = list_remote_files(client, session, CLOUD_WORKSPACE_PATH, max_entries=max_entries)
    staging = root.parent / f"{STAGING_PREFIX}{session.sandbox_id[:12]}-{uuid.uuid4().hex[:8]}"
    staging.mkdir(mode=0o700)
    stats = {"downloaded_files": 0, "downloaded_bytes": 0, "removed_files": 0}
    try:
        total = 0
        for relative, size in remote:
            if size > max_file_bytes:
                raise CloudWorkspaceTooLargeError(f"cloud file {relative} is {size} bytes, limit {max_file_bytes}")
            data = client.read_file(session.handle, f"{CLOUD_WORKSPACE_PATH}/{relative}", user=session.command_user)
            total += len(data)
            if total > max_total_bytes:
                raise CloudWorkspaceTooLargeError(f"cloud workspace totals over {max_total_bytes} bytes")
            target = _safe_target(staging, relative)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        # 校验通过，应用回宿主机目录。属主规范放在 finally：中途报错也不留 root 属主的文件。
        root.mkdir(parents=True, exist_ok=True)
        try:
            remote_names = {relative for relative, _ in remote}
            # 1. 云端已经没有的文件，宿主机也删掉；只看过滤范围内的条目。
            for full, relative in scan_workspace(root):
                if relative not in remote_names:
                    full.unlink()
                    stats["removed_files"] += 1
            # 2. 为新内容腾出位置：逐级清掉祖先上的旧软链接与非目录条目，再处理同名的
            #    旧文件、旧目录（真实目录只清空过滤范围内的内容，受保护文件在就拒绝覆盖）。
            for relative, _size in remote:
                _clear_conflicts(root, relative)
            # 3. 内容有变化的文件原子替换。
            for relative, _size in remote:
                source = staging / relative
                target = _safe_target(root, relative)
                target.parent.mkdir(parents=True, exist_ok=True)
                payload = source.read_bytes()
                if not target.exists() or target.read_bytes() != payload:
                    temp = target.with_name(f".{target.name}.cloud-tmp-{uuid.uuid4().hex[:6]}")
                    temp.write_bytes(payload)
                    try:
                        os.replace(temp, target)
                    except OSError:
                        temp.unlink(missing_ok=True)  # 替换失败不留半成品文件
                        raise
                    stats["downloaded_files"] += 1
                    stats["downloaded_bytes"] += len(payload)
            # 4. 变空的子目录自底向上删除；过滤范围内的才动，根目录本身保留。
            for dirpath, dirnames, _filenames in os.walk(root, topdown=False):
                current = Path(dirpath)
                if current == root or current.is_symlink():
                    continue
                if not _in_scope(root, current.relative_to(root).as_posix()):
                    continue
                try:
                    current.rmdir()
                except OSError:
                    pass
        finally:
            _normalize_ownership(root)
    finally:
        _remove_tree(staging)
    return stats


# ----------------------------------------------------------------------
# main entry
# ----------------------------------------------------------------------
def run_in_cloud_sandbox(
    config,
    task_id: str,
    dataset_ids: List[str] | None,
    code: str,
    libraries: List[str] | None,
    timeout_seconds: float | None,
    *,
    paths_dataset_csv: str | None = None,
    path_manifest_csv: str | None = None,
    queue_wait_ms: int = 0,
    resource_class: str = "STANDARD",
    memory_limit_bytes: int | None = None,  # 云端模板固定，忽略
    effective_output_limits: Dict[str, Any] | None = None,
    workspace_mount: WorkspaceMount | None = None,
    collect_artifacts: bool = False,
    collect_artifact_max_bytes: int | None = None,
    cloud_settings: CloudSettings,
    runtime_image_ref: str | None = None,
    on_sandbox_created: Callable[[str], None] | None = None,
    archive_limits: Dict[str, int] | None = None,
    client: AliyunSandboxClient | None = None,
) -> dict:
    """Cloud counterpart of ``sandbox_runner.run_in_sandbox``; same result shape.

    ``runtime_image_ref`` 是任务记录里冻结的 ``aliyun:<地域>:<模板>``；传了就按它
    创建沙箱（排队期间改了机器配置也不影响），没传才用当前机器配置。
    """
    if effective_output_limits is None:
        raise ValueError("cloud tasks require effective_output_limits (bounded wrapper path)")
    timeout = timeout_seconds or config.execution_timeout_seconds
    limits = archive_limits or {}
    max_entries = int(limits.get("archiveMaxEntries", 10000))
    max_file_bytes = cloud_settings.upload_max_bytes
    max_total_bytes = cloud_settings.upload_max_bytes
    settings = cloud_settings
    image_ref = cloud_settings.image_ref
    if runtime_image_ref:
        parsed = parse_aliyun_image_ref(runtime_image_ref)
        if parsed is None:
            raise ValueError(f"invalid cloud image reference: {runtime_image_ref!r}")
        settings = cloud_settings.for_region_and_template(*parsed)
        image_ref = runtime_image_ref
    elif parse_aliyun_image_ref(image_ref) is None:
        raise ValueError(f"invalid cloud image reference: {image_ref!r}")
    client = client or AliyunSandboxClient(settings)

    # 创建沙箱之前复核一次输入体积（数据集与工作区都查，没有工作区的任务也查数据集）：
    # 允许名单显式指定的任务在创建接口处不拦截，超限在这里以任务失败结束，不花创建
    # 沙箱的时间；也拦住排队期间工作区被写超限的情况。
    check_dataset_budget(config, dataset_ids, paths_dataset_csv, max_file_bytes=max_file_bytes)
    if workspace_mount is not None:
        check_upload_budget(
            scan_workspace(Path(workspace_mount.host_dir)),
            max_file_bytes=max_file_bytes,
            max_total_bytes=max_total_bytes,
            max_entries=max_entries,
        )
    if not settings.api_key:
        # 进程重启后机器配置里的钥匙可能被清空；冻结为云端的任务在这里直接失败，
        # 不带着空钥匙去创建沙箱。
        raise CloudSandboxError("E2B_API_KEY is missing for frozen cloud task")

    t0 = time.monotonic()
    t_create = time.monotonic()
    handle = client.create(
        timeout_seconds=int(timeout) + SANDBOX_LIFETIME_MARGIN_SECONDS,
        metadata={"taskId": task_id, "deploymentId": config.deployment_id},
        envs={"AF_RUNTIME_ENVIRONMENT_FILE": f"{config.workdir.rstrip('/')}/{RUNTIME_ENVIRONMENT_FILE_NAME}"},
        template=settings.template,
    )
    sandbox_id = client.sandbox_id(handle)
    create_ms = int((time.monotonic() - t_create) * 1000)
    logger.info("CLOUD_SANDBOX_CREATED task=%s sandbox_id=%s image=%s create_ms=%s", task_id, sandbox_id, image_ref, create_ms)
    session = CloudSession(client, handle, sandbox_id=sandbox_id, command_user=config.container_user)
    result: Dict[str, Any] | None = None
    sync_stats: Dict[str, Any] = {}
    try:
        # 先落库再执行：之后无论成败，任务表里都能查到沙箱编号。
        if on_sandbox_created is not None:
            on_sandbox_created(sandbox_id)
        init = init_cloud_sandbox(client, session, child_user=config.container_user, config=config)
        init_timings = init["timings"]
        session.command_user = init["user"]
        if workspace_mount is not None:
            sync_stats.update(
                upload_workspace(
                    client,
                    session,
                    workspace_mount.host_dir,
                    max_file_bytes=max_file_bytes,
                    max_total_bytes=max_total_bytes,
                    max_entries=max_entries,
                    cancel_requested=lambda: _cancel_requested(task_id),
                )
            )
            if sync_stats.get("upload_stopped_by_cancel"):
                # 上传中途被取消：云沙箱里只有半截工作区，既不运行脚本也不同步回来，
                # 直接按已取消收尾，宿主机工作区保持执行前的状态。
                logger.info("CLOUD_TASK_CANCELLED_DURING_UPLOAD task=%s sandbox_id=%s sync=%s", task_id, sandbox_id, sync_stats)
                execution_environment = collect_cloud_environment(image_ref)
                result = _cancelled_before_run_result(
                    config=config,
                    dataset_ids=dataset_ids,
                    sandbox_id=sandbox_id,
                    queue_wait_ms=queue_wait_ms,
                    resource_class=resource_class,
                    execution_environment=execution_environment,
                    init_timings=init_timings,
                    create_ms=create_ms,
                    sync_stats=sync_stats,
                    t0=t0,
                )
                return result
            # 上传完成后再整体赋权一次：文件接口写出的属主未必是执行用户。
            _exec_root_checked(
                session, ["chown", "-R", f"{init['uid']}:{init['gid']}", config.workdir.rstrip("/")], "chown-workspace"
            )
            _verify_persistent_workspace_writable(session, CLOUD_WORKSPACE_PATH)
        execution_environment = collect_cloud_environment(image_ref)
        write_runtime_environment_to_container(
            session, execution_environment, f"{config.workdir.rstrip('/')}/{RUNTIME_ENVIRONMENT_FILE_NAME}"
        )
        result = run_in_open_session(
            config,
            session,
            task_id,
            dataset_ids,
            code,
            libraries,
            timeout_seconds,
            paths_dataset_csv=paths_dataset_csv,
            path_manifest_csv=path_manifest_csv,
            queue_wait_ms=queue_wait_ms,
            container_id=sandbox_id,
            resource_class=resource_class,
            effective_output_limits=effective_output_limits,
            execution_environment=execution_environment,
            persistent_workspace=(CLOUD_WORKSPACE_PATH if workspace_mount else None),
            collect_artifacts=collect_artifacts,
            collect_artifact_max_bytes=collect_artifact_max_bytes,
            sampler_factory=cloud_sampler_factory,
            oom_check=never_oom_killed,
            environment_collector=lambda **_kwargs: collect_cloud_environment(image_ref),
        )
        # 云端没有容器编号；沙箱编号就是这里的「容器编号」，与任务表里落库的值一致。
        result["container_id"] = sandbox_id
        timings = result.setdefault("timings", {})
        timings.update(init_timings)
        timings["container_create_ms"] = create_ms
        safe_to_continue = False
        if workspace_mount is not None:
            completed_safely = result.get("workspace_script_completed_safely") is True
            cancel_observed = bool(result.get("cancel_observed"))
            if completed_safely and not cancel_observed:
                sync_stats.update(
                    download_workspace(
                        client,
                        session,
                        workspace_mount.host_dir,
                        max_file_bytes=max_file_bytes,
                        max_total_bytes=max_total_bytes,
                        max_entries=max_entries,
                    )
                )
                safe_to_continue = True
            else:
                logger.info(
                    "CLOUD_WORKSPACE_DOWNLOAD_SKIPPED task=%s sandbox_id=%s completed_safely=%s cancel_observed=%s",
                    task_id, sandbox_id, completed_safely, cancel_observed,
                )
        result["workspace_safe_to_continue"] = safe_to_continue
        timings["cloud_sync"] = dict(sync_stats)
        timings["total_duration_ms"] = int((time.monotonic() - t0) * 1000)
        logger.info(
            "CLOUD_TASK_DONE task=%s sandbox_id=%s exit_code=%s total_duration_ms=%s sync=%s",
            task_id, sandbox_id, result.get("exit_code"), timings["total_duration_ms"], sync_stats,
        )
        return result
    finally:
        killed = client.kill(sandbox_id)
        logger.info("CLOUD_SANDBOX_DESTROYED task=%s sandbox_id=%s killed=%s", task_id, sandbox_id, killed)


def _cancelled_before_run_result(
    *,
    config,
    dataset_ids: List[str] | None,
    sandbox_id: str,
    queue_wait_ms: int,
    resource_class: str,
    execution_environment: ExecutionEnvironment,
    init_timings: Dict[str, int],
    create_ms: int,
    sync_stats: Dict[str, Any],
    t0: float,
) -> Dict[str, Any]:
    """上传中途被取消时的结果：与 ``run_in_open_session`` 观察到取消时的返回同形。

    主流程按 ``cancel_observed`` 写已取消终态（不可重试、退出原因 CANCELED），
    宿主机工作区不做任何改动。
    """
    timings: Dict[str, Any] = dict(init_timings)
    timings["container_create_ms"] = create_ms
    timings["cloud_sync"] = dict(sync_stats)
    timings["total_duration_ms"] = int((time.monotonic() - t0) * 1000)
    return {
        "workspace_script_completed_safely": False,
        "exit_code": -1,
        "stdout": "",
        "stderr": "cancel requested while the workspace was being uploaded; the script did not run",
        "dataset_dir": (f"{config.workdir}/input/{dataset_ids[0]}" if dataset_ids else ""),
        "timings": timings,
        "container_id": sandbox_id,
        "resource_usage": SandboxResourceUsage(
            resource_class=resource_class,
            queue_wait_millis=queue_wait_ms,
            exit_reason="CANCELED",
            attribution_complete=False,
            missing_fields=[
                "cpuMillis",
                "memoryPeakBytes",
                "logicalBytesScanned",
                "prepareMillis",
                "executionWallMillis",
                "cleanupMillis",
                "datasetOpenCount",
            ],
        ).model_dump(mode="json"),
        "finance_record_channel": None,
        "cancel_observed": True,
        "collected_artifacts": None,
        "skipped_artifacts": None,
        "execution_environment": execution_environment.model_dump(mode="json"),
        # 云端工作区只有半截，宿主机工作区没有动过：下一轮按「不能原地继续」处理。
        "workspace_safe_to_continue": False,
    }


def _cancel_requested(task_id: str) -> bool:
    from ..cancel_registry import registry as cancel_registry

    handle = cancel_registry.get(task_id)
    return handle is not None and handle.stop_requested()
