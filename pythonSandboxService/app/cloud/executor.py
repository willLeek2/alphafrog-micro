"""阿里云沙箱执行器：与 ``sandbox_runner.run_in_sandbox`` 同形的云端版本。

一次任务的完整过程（与本地 Docker 的差异都在这一个文件里）：

1. ``Sandbox.create`` 创建沙箱，拿到 ``sandbox_id`` 后立即回调 ``on_sandbox_created``
   让任务表先记下编号——后面无论成功、超时还是异常，都能在任务表里查到沙箱；
2. 以 root 初始化：确认非特权执行用户、建目录、上传平台脚本（两层结构，与本地
   运行镜像一致）、对 ``/sandbox`` 统一赋权，然后把平台脚本目录改成 root 只读；
3. 工作区上行同步：宿主机目录里的常规文件（按 ``archive_pack._is_excluded`` 过滤、
   跳过符号链接）逐个上传到云沙箱的 ``/sandbox/workspace``；
4. 以执行用户身份做写入探测、写运行环境文件，再复用 ``run_in_open_session``
   ——它是传输无关的，只通过 ``session`` 交互；
5. 工作区下行同步：包装器自身正常退出（含用户脚本非零退出）才同步；主动取消、
   超时、包装器崩溃都跳过同步，保留宿主机执行前的状态；
6. ``finally`` 里销毁沙箱。

下行同步的三个硬规则（审查细则 1）：
- 先在同盘暂存目录里校验完整、再应用回宿主机目录；暂存目录名不以 ``ws-restore-``
  开头（服务启动时会清理那种名字的目录）；
- 落盘后规范属主为 ``10000:10001``（本地任务容器的用户），目录 0755、文件 0644，
  这样同一运行的下一轮任务落回本地 Docker 时仍能改动这些文件；
- 用户脚本退出码为 0 但云端工作区超出单文件、总体积或条目数上限时抛出异常，
  任务记为 FAILED，不静默丢文件。
"""

from __future__ import annotations

import logging
import os
import shlex
import time
import uuid
from pathlib import Path
from typing import Any, Callable, Dict, List, Tuple

from ..archive_pack import _is_excluded, _normalize_ownership
from ..cloud.session import CloudSession
from ..cloud.settings import CHILD_GID, CHILD_UID, CloudSettings, parse_aliyun_image_ref
from ..providers.aliyun import AliyunSandboxClient, CloudSandboxError
from ..runtime_environment import (
    ExecutionEnvironment,
    _canonical_bytes,
    _sha256_hex_digest,
    write_runtime_environment_to_container,
)
from ..sandbox_runner import (
    RUNTIME_ENVIRONMENT_FILE_NAME,
    SANDBOX_PLATFORM_DIR,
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

PLATFORM_TOP_LEVEL_FILES = ("af_dataset_loader.py", "dataset_manifest.py")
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


class InputTooLargeForCloudError(ValueError):
    """上传前的体积或条目数预检不通过。"""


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
    """云沙箱没有 Docker 采样器；抛错让采集器把用量记为「缺失」而不是假数据。"""

    def _sample() -> Tuple[int, int]:
        raise NotImplementedError("cloud sandboxes have no Docker usage sampler")

    return _sample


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


def _exec_as_root(session: CloudSession, argv: List[str], what: str) -> None:
    previous = session.command_user
    session.command_user = "root"
    try:
        _exec_checked(session, argv, what)
    finally:
        session.command_user = previous


def init_cloud_sandbox(client: AliyunSandboxClient, session: CloudSession, *, child_user: str, config) -> Dict[str, int]:
    """以 root 完成初始化；返回各步耗时（毫秒）。"""
    workdir = config.workdir.rstrip("/")
    timings: Dict[str, int] = {}
    t0 = time.monotonic()
    # 1. 非特权执行用户：官方模板没有预建，幂等创建（组不存在就先建组）。
    _exec_as_root(
        session,
        ["sh", "-c", f"id -g {CHILD_GID} >/dev/null 2>&1 || groupadd -g {CHILD_GID} {child_user}"],
        "groupadd",
    )
    _exec_as_root(
        session,
        [
            "sh",
            "-c",
            f"id -u {child_user} >/dev/null 2>&1 || useradd -u {CHILD_UID} -g {CHILD_GID} -M -s /sbin/nologin {child_user}",
        ],
        "useradd",
    )
    _exec_as_root(
        session,
        ["sh", "-c", f"test \"$(id -u {child_user})\" = {CHILD_UID} && test \"$(id -g {child_user})\" = {CHILD_GID}"],
        "user-identity",
    )
    # 2. 目录：任务控制根、任务工作区根、工作区、输入目录、平台脚本两层目录。
    _exec_as_root(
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
    # 3. 平台脚本（root 身份上传，下一步统一赋权后再收紧为只读）。
    t1 = time.monotonic()
    for source, target in platform_upload_plan(service_root()):
        client.write_file(session.handle, target, source.read_bytes(), user="root")
    timings["init_platform_ms"] = int((time.monotonic() - t1) * 1000)
    # 4. /sandbox 整体交给执行用户；平台脚本目录改为 root 所有、只读。
    _exec_as_root(session, ["chown", "-R", f"{CHILD_UID}:{CHILD_GID}", workdir], "chown-sandbox")
    _exec_as_root(
        session,
        ["sh", "-c", f"chown -R root:root {SANDBOX_PLATFORM_DIR} && chmod -R u=rwX,go=rX {SANDBOX_PLATFORM_DIR}"],
        "platform-readonly",
    )
    timings["init_total_ms"] = int((time.monotonic() - t0) * 1000)
    return timings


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


def upload_workspace(
    client: AliyunSandboxClient,
    session: CloudSession,
    host_dir: str,
    *,
    max_file_bytes: int,
    max_total_bytes: int,
    max_entries: int,
) -> Dict[str, int]:
    """把宿主机工作区目录上传到云沙箱的 ``/sandbox/workspace``。"""
    root = Path(host_dir)
    files = scan_workspace(root)
    total = check_upload_budget(files, max_file_bytes=max_file_bytes, max_total_bytes=max_total_bytes, max_entries=max_entries)
    remote_dirs = [f"{CLOUD_WORKSPACE_PATH}/{relative}" for relative in scan_workspace_dirs(root)]
    if remote_dirs:
        _exec_checked(session, ["mkdir", "-p", *remote_dirs], "workspace-mkdir")
    for full, relative in files:
        client.write_file(session.handle, f"{CLOUD_WORKSPACE_PATH}/{relative}", full.read_bytes(), user=session.command_user)
    return {"uploaded_files": len(files), "uploaded_bytes": total}


# ----------------------------------------------------------------------
# workspace download
# ----------------------------------------------------------------------
def list_remote_files(client: AliyunSandboxClient, session: CloudSession, root: str) -> List[Tuple[str, int]]:
    """递归列出云端目录下的常规文件 (相对 POSIX 文件名, 字节数)，应用同样的排除规则。"""
    result: List[Tuple[str, int]] = []
    stack = [root]
    while stack:
        current = stack.pop()
        for entry in client.list_dir(session.handle, current, user=session.command_user):
            if _is_excluded(entry.name):
                continue
            if entry.is_dir:
                stack.append(entry.path)
            else:
                result.append((Path(entry.path).relative_to(root).as_posix(), entry.size))
    return sorted(result)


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
    抛出；校验通过后写回、删除云端已不存在的文件（只限过滤范围内的条目）、
    规范属主，最后删除暂存目录。
    """
    root = Path(host_dir)
    remote = list_remote_files(client, session, CLOUD_WORKSPACE_PATH)
    if len(remote) > max_entries:
        raise CloudWorkspaceTooLargeError(f"cloud workspace has {len(remote)} files, limit {max_entries}")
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
            target = staging / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        # 校验通过，应用回宿主机目录：内容有变化的文件原子替换。
        for relative, _size in remote:
            source = staging / relative
            target = root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            payload = source.read_bytes()
            if not target.exists() or target.read_bytes() != payload:
                temp = target.with_name(f".{target.name}.cloud-tmp-{uuid.uuid4().hex[:6]}")
                temp.write_bytes(payload)
                os.replace(temp, target)
                stats["downloaded_files"] += 1
                stats["downloaded_bytes"] += len(payload)
        # 云端已经没有的文件，宿主机也删掉；只看过滤范围内的条目。
        remote_names = {relative for relative, _ in remote}
        for full, relative in scan_workspace(root):
            if relative not in remote_names:
                full.unlink()
                stats["removed_files"] += 1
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
    on_sandbox_created: Callable[[str], None] | None = None,
    archive_limits: Dict[str, int] | None = None,
    client: AliyunSandboxClient | None = None,
) -> dict:
    """Cloud counterpart of ``sandbox_runner.run_in_sandbox``; same result shape."""
    if effective_output_limits is None:
        raise ValueError("cloud tasks require effective_output_limits (bounded wrapper path)")
    timeout = timeout_seconds or config.execution_timeout_seconds
    client = client or AliyunSandboxClient(cloud_settings)
    limits = archive_limits or {}
    max_entries = int(limits.get("archiveMaxEntries", 10000))
    max_file_bytes = cloud_settings.upload_max_bytes
    max_total_bytes = cloud_settings.upload_max_bytes
    image_ref = cloud_settings.image_ref
    if parse_aliyun_image_ref(image_ref) is None:
        raise ValueError(f"invalid cloud image reference: {image_ref!r}")

    t0 = time.monotonic()
    t_create = time.monotonic()
    handle = client.create(
        timeout_seconds=int(timeout) + SANDBOX_LIFETIME_MARGIN_SECONDS,
        metadata={"taskId": task_id, "deploymentId": config.deployment_id},
        envs={"AF_RUNTIME_ENVIRONMENT_FILE": f"{config.workdir.rstrip('/')}/{RUNTIME_ENVIRONMENT_FILE_NAME}"},
    )
    sandbox_id = client.sandbox_id(handle)
    create_ms = int((time.monotonic() - t_create) * 1000)
    logger.info("CLOUD_SANDBOX_CREATED task=%s sandbox_id=%s image=%s create_ms=%s", task_id, sandbox_id, image_ref, create_ms)
    session = CloudSession(client, handle, sandbox_id=sandbox_id, command_user=config.container_user)
    result: Dict[str, Any] | None = None
    sync_stats: Dict[str, int] = {}
    try:
        # 先落库再执行：之后无论成败，任务表里都能查到沙箱编号。
        if on_sandbox_created is not None:
            on_sandbox_created(sandbox_id)
        init_timings = init_cloud_sandbox(client, session, child_user=config.container_user, config=config)
        if workspace_mount is not None:
            sync_stats.update(
                upload_workspace(
                    client,
                    session,
                    workspace_mount.host_dir,
                    max_file_bytes=max_file_bytes,
                    max_total_bytes=max_total_bytes,
                    max_entries=max_entries,
                )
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
