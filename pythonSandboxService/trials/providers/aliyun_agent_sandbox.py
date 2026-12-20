"""阿里云「Agent Sandbox」提供方：真实实现（e2b 兼容接口）。

试验环境已于 2026-12-20 就绪（地域 cn-beijing、模板 ho5f4638c8aps8eddk8a），
本类把骨架占位换成了真实实现。调用形状分两档写清楚：

- 2026-12-20 已在测试机实测通过：创建（Sandbox.create）、执行命令
  （commands.run）、查状态（get_info）、销毁（kill）——冒烟脚本对真实服务
  验证过创建约 480~520 毫秒、执行约 100 毫秒；
- 待首次运行验证：暂停（pause）、恢复（Sandbox.connect）、文件读写
  （files.write / files.read）、签名链接（upload_url / download_url）——
  签名链接通道本次刻意不实现，等对象存储桶就绪后再补（见 upload/download
  的说明）。这些方法签名的来源与实测结论一致：都是 2026-12-20 在本机临时
  环境装 `e2b==2.31.0` 后用 inspect 读出的（只读签名，未调用厂商接口）。

安全约定：钥匙只从环境变量 E2B_API_KEY 读进进程内存，不打印、不落盘、
不进任何异常消息与 raw 字典。所有厂商异常包装成 TrialError 前都过
_redact，异常原文里若混入钥匙一律替换成 ***。
"""

from __future__ import annotations

import hashlib
import os
import shlex
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any

from trials.errors import TrialEnvironmentError, TrialError
from trials.providers.base import (
    PROVIDER_ALIYUN_AGENT_SANDBOX,
    CreateSandboxInput,
    ExecInput,
    ExecResult,
    SandboxHandle,
    SandboxIdInput,
    SandboxProvider,
    SandboxStatus,
    TransferInput,
    TransferResult,
)

# 钥匙所在的环境变量（骨架阶段已核实的名字，开发包自己也读这个变量；
# 试验统一显式传参，不依赖开发包的默认读取）。
API_KEY_ENV_VAR = "E2B_API_KEY"

# 沙箱模板所在的环境变量：调用方没有给镜像引用时（文件同步场景没有 --image）
# 从这里取。开发包 e2b 2.31.0 对 template=None 会退回它自己的默认模板名
# "base"（Sandbox.default_template），阿里云一侧没有这个名字，所以空模板
# 绝不能落到开发包——要么调用方给、要么这里给，都没有就报清楚的错。
TEMPLATE_ENV_VAR = "AF_TRIAL_SANDBOX_TEMPLATE"

# 只读探测的超时秒数：探测只是确认钥匙与地域可用，超时按不可达处理。
PROBE_TIMEOUT_SECONDS = 15
# 文件传输给开发包的请求超时秒数。开发包默认 60 秒，50 兆字节档的传输在
# 慢网络下可能超过它，这里放宽到 300 秒。待首次运行验证：阿里云侧实际的
# 传输耗时分布，跑完 50 兆字节档后按实测回填。
TRANSFER_REQUEST_TIMEOUT_SECONDS = 300


def _utc_now_iso() -> str:
    """当前 UTC 时间的 ISO-8601 字符串（秒级）。句柄的 created_at 用它。"""
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _redact(text: str) -> str:
    """把文本里的钥匙值替换成 ***。

    厂商开发包的异常原文可能把请求头或配置整个拼进消息；在包装成 TrialError
    之前必须过这里。钥匙在调用时才从环境变量读，保证测到的始终是当前值。
    """
    key = os.environ.get(API_KEY_ENV_VAR, "").strip()
    if key and key in text:
        return text.replace(key, "***")
    return text


def _probe_sandboxes(api_url: str, api_key: str) -> int:
    """只读探测：带钥匙 GET {api_url}/sandboxes，返回 HTTP 状态码。

    与测试机冒烟脚本完全同形的请求（同样的头 X-API-Key、同样的只读接口）。
    网络层错误直接抛出（urllib.error.HTTPError 除外——它代表服务端有响应，
    状态码由调用方读取），调用方负责区分处理。
    """
    request = urllib.request.Request(
        f"{api_url}/sandboxes",
        headers={"X-API-Key": api_key},
        method="GET",
    )
    with urllib.request.urlopen(request, timeout=PROBE_TIMEOUT_SECONDS) as response:
        return int(response.status)


def _status_text(value: Any) -> str:
    """把开发包返回的状态对象转成文本。

    state 是枚举（取值 paused/running），started_at / end_at 是 datetime；
    枚举先取 .value，其余 str() 化，保证放进 raw 字典后可以 JSON 落盘。
    """
    inner = getattr(value, "value", value)
    return str(inner)


@dataclass
class _Connection:
    """一组连接参数：接入点与域名都按地域拼出（已核实形状）。"""

    api_key: str
    api_url: str
    domain: str


class AliyunAgentSandboxProvider(SandboxProvider):
    """阿里云 Agent Sandbox 提供方（e2b 兼容接口）。

    region 是沙箱所在地域，来自命令行 --region（run_trial 构造提供方时传入）。
    接入点按地域分开、钥匙与地域绑定，守卫与每个真实操作都按同一地域拼接入点。
    """

    name: str = PROVIDER_ALIYUN_AGENT_SANDBOX

    def __init__(self, region: str | None = None) -> None:
        self.region = (region or "").strip() or None
        # 已创建的沙箱的活句柄按 sandbox_id 缓存：同一实例后续的执行/传输/
        # 暂停/查状态都复用它，避免重复连接。句柄不在缓存时回退到 connect。
        self._sandboxes: dict[str, Any] = {}

    # ------------------------------------------------------------------
    # 内部工具
    # ------------------------------------------------------------------

    def _sdk(self) -> tuple[Any, Any]:
        """延迟导入厂商开发包，返回 (e2b 模块, SandboxLifecycle)。

        刻意不在模块顶层 import：生产沙箱服务不装 e2b，试验也只在真的要
        操作沙箱时才需要它。测试用假模块替换 sys.modules["e2b"] 与
        sys.modules["e2b.sandbox.sandbox_api"] 即可注入。
        """
        import e2b
        from e2b.sandbox.sandbox_api import SandboxLifecycle

        return e2b, SandboxLifecycle

    def _require_region(self) -> str:
        if not self.region:
            raise TrialError("未提供沙箱地域：构造提供方时必须传入 region（命令行 --region）")
        return self.region

    def _require_key(self) -> str:
        key = os.environ.get(API_KEY_ENV_VAR, "").strip()
        if not key:
            raise TrialEnvironmentError(
                f"未设置 {API_KEY_ENV_VAR} 环境变量（试验钥匙），拒绝执行"
            )
        return key

    def _connection(self, region: str | None = None) -> _Connection:
        """按地域拼出连接参数。形状 2026-12-20 在测试机冒烟验证过。

        region 缺省用构造时传入的地域；create 允许用 CreateSandboxInput.region
        覆盖（两者在命令行流程里是同一个值，都来自 --region）。
        """
        resolved = (region or self.region or "").strip()
        if not resolved:
            raise TrialError("未提供沙箱地域：构造提供方时必须传入 region（命令行 --region）")
        return _Connection(
            api_key=self._require_key(),
            api_url=f"https://api.{resolved}.sandbox.aliyuncs.com",
            domain=f"{resolved}.sandbox.aliyuncs.com",
        )

    def _wrap_failure(self, action: str, exc: Exception) -> TrialError:
        """把厂商异常包装成 TrialError：带异常类名与脱敏后的消息。"""
        return TrialError(
            f"{action}失败（{type(exc).__name__}）：{_redact(str(exc))}"
        )

    def _resolve_template(self, image_ref: str | None) -> str:
        """创建沙箱用的模板：调用方给的镜像引用优先，没有就取环境变量。

        开发包对 template=None 会退回默认模板名 "base"（e2b 2.31.0 的
        Sandbox.default_template），阿里云一侧没有这个名字，所以空模板不允许
        落到开发包：冷启动用命令行 --image 传预热模板或自定义镜像；文件同步
        没有 --image，由环境变量 AF_TRIAL_SANDBOX_TEMPLATE 指定（测试机填
        当前可用的预热模板）。两者都没有时在发任何请求之前报错。
        """
        template = (image_ref or "").strip() or os.environ.get(TEMPLATE_ENV_VAR, "").strip()
        if not template:
            raise TrialError(
                "创建沙箱缺少模板：冷启动通过 --image 提供；文件同步通过环境变量 "
                f"{TEMPLATE_ENV_VAR} 提供（填试验环境当前可用的预热模板）。"
                "开发包对空模板会退回默认名 base，阿里云一侧没有这个模板"
            )
        return template

    def _handle(self, sandbox_id: str) -> Any:
        """按 sandbox_id 取活句柄：优先用缓存，没有就 connect 重连。

        缓存只在同一个进程里有效；命令行一次运行一个进程，冷启动与文件同步
        的每一步都连续发生，缓存基本总能命中。重连（Sandbox.connect 类形式）
        会把暂停中的沙箱自动恢复，形状待首次运行验证。
        """
        cached = self._sandboxes.get(sandbox_id)
        if cached is not None:
            return cached
        module, _ = self._sdk()
        conn = self._connection()
        try:
            sbx = module.Sandbox.connect(
                sandbox_id,
                api_key=conn.api_key,
                api_url=conn.api_url,
                domain=conn.domain,
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"重连沙箱 {sandbox_id}", exc) from exc
        self._sandboxes[sandbox_id] = sbx
        return sbx

    # ------------------------------------------------------------------
    # 守卫
    # ------------------------------------------------------------------

    def assert_trial_environment(self) -> None:
        """守卫：试验标记、钥匙、钥匙与地域的匹配三项依次核对。

        1. AF_TRIAL_PROVIDER_PROFILE 必须等于 trial（骨架阶段的标记，保留）；
        2. 环境变量 E2B_API_KEY 必须存在且非空；
        3. 用钥匙对该地域的接入点做一次只读探测（GET /sandboxes，与冒烟脚本
           同形）：200 说明钥匙在这个地域有效、来源地址在允许名单内。401 说明
           钥匙与地域不匹配（钥匙与地域绑定）；403 说明本机公网地址不在钥匙的
           来源地址允许名单内（配了代理时请求会从代理出口出去，必须让
           *.sandbox.aliyuncs.com 绕过代理或清掉代理变量）。

        待核实：来源地址允许名单的判定逻辑以服务端为准；401/403 的中文结论
        是按 2026-12-20 冒烟实测的两种响应写的，若服务端语义变化再回填。
        """
        profile = os.environ.get("AF_TRIAL_PROVIDER_PROFILE", "").strip()
        if profile != "trial":
            raise TrialEnvironmentError(
                "未检测到试验环境标记 AF_TRIAL_PROVIDER_PROFILE=trial，拒绝执行"
            )
        # 钥匙缺失与地域缺失都在发请求之前拦下。
        api_key = self._require_key()
        conn = self._connection()
        try:
            status = _probe_sandboxes(conn.api_url, api_key)
        except urllib.error.HTTPError as exc:
            status = int(exc.code)
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            # 不可达：消息里只带异常类名与脱敏后的原文（原文不含钥匙——钥匙
            # 在请求头里，URL 里没有），不给使用者留"看起来像地址"的线索。
            raise TrialEnvironmentError(
                f"试验接入点探测失败（{type(exc).__name__}）：{_redact(str(exc))}；"
                "请检查网络连通性与代理设置"
            ) from exc
        if status == 200:
            return
        if status == 401:
            raise TrialEnvironmentError(
                "试验钥匙在该地域无效（接入点返回 401）：钥匙与地域绑定，"
                f"请核对钥匙所在地域与命令行 --region（当前 {self.region}）是否一致"
            )
        if status == 403:
            raise TrialEnvironmentError(
                "本机地址不在试验钥匙的来源地址允许名单内（接入点返回 403）："
                "请让 *.sandbox.aliyuncs.com 绕过代理（或清掉 http_proxy/https_proxy）"
                "后重试；名单本身请在试验账号控制台核对"
            )
        raise TrialEnvironmentError(
            f"试验接入点返回异常状态（{status}）：钥匙或账号配置待核对"
        )

    # ------------------------------------------------------------------
    # 沙箱操作
    # ------------------------------------------------------------------

    def create(self, spec: CreateSandboxInput) -> SandboxHandle:
        """新建一个沙箱实例，返回句柄。

        开发包对应方法：``Sandbox.create(template=, timeout=<秒>, metadata=,
        envs=, allow_internet_access=True, network=SandboxNetworkOpts(...),
        lifecycle=SandboxLifecycle(on_timeout='pause'|'kill', auto_resume=),
        api_key=, api_url=, domain=)``。2026-12-20 已在测试机实测。

        注意两点：出网开关默认是开着的（allow_internet_access=True），要做成
        只放白名单必须在创建时传 network.allow_out；`timeout` 是沙箱最长存活
        秒数，到期按 lifecycle.on_timeout 处理，试验里一律用 'kill' 防止实例泄漏
        持续计费。模板按 _resolve_template 解析：image_ref 为空时取环境变量
        AF_TRIAL_SANDBOX_TEMPLATE（文件同步场景），两者都空直接报错——开发包
        对空模板会退回默认名 "base"，阿里云一侧没有这个模板。
        """
        module, lifecycle_cls = self._sdk()
        region = (spec.region or self.region or "").strip()
        if not region:
            raise TrialError("未提供沙箱地域：CreateSandboxInput.region 或构造参数 region 必须有其一")
        template = self._resolve_template(spec.image_ref)
        conn = self._connection(region)
        started = time.perf_counter()
        try:
            sbx = module.Sandbox.create(
                template=template,
                timeout=spec.timeout_seconds,
                lifecycle=lifecycle_cls(on_timeout="kill"),
                api_key=conn.api_key,
                api_url=conn.api_url,
                domain=conn.domain,
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure("创建沙箱", exc) from exc
        duration_ms = int((time.perf_counter() - started) * 1000)
        sandbox_id = str(sbx.sandbox_id)
        # 活句柄入缓存：后续 exec/upload/download/pause/status 复用。
        self._sandboxes[sandbox_id] = sbx
        return SandboxHandle(
            sandbox_id=sandbox_id,
            provider=self.name,
            region=region,
            created_at=_utc_now_iso(),
        )

    def exec(self, spec: ExecInput) -> ExecResult:
        """在沙箱内执行命令，返回退出码与输出。

        开发包对应方法：``sbx.commands.run(cmd, timeout=<秒>, ...)``，返回
        ``CommandResult(stdout, stderr, exit_code, error)``。2026-12-20 已在
        测试机实测（echo 等短命令约 100 毫秒）。

        命令拼接：spec.command 是参数列表，用 shlex.quote 逐段加引号后拼成
        一条 shell 字符串再交给开发包（开发包在沙箱里按 /bin/bash -l -c 执行）。
        `timeout` 参数在开发包 2.31.0 的签名里存在（默认 60 秒，单位秒，约束
        命令连接时长），已核对签名后实传。待核实：阿里云侧超时的真实语义
        （超时算失败还是杀进程），以及 error 字段在非零退出码时是否为空。
        """
        sbx = self._handle(spec.sandbox_id)
        cmd = " ".join(shlex.quote(part) for part in spec.command)
        started = time.perf_counter()
        try:
            result = sbx.commands.run(cmd, timeout=spec.timeout_seconds)
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"在沙箱 {spec.sandbox_id} 执行命令", exc) from exc
        duration_ms = int((time.perf_counter() - started) * 1000)
        return ExecResult(
            exit_code=int(result.exit_code),
            stdout=str(result.stdout),
            stderr=str(result.stderr),
            duration_ms=duration_ms,
        )

    def upload(self, spec: TransferInput) -> TransferResult:
        """把本地文件传进沙箱，返回传输耗时与 sha256。

        transfer_mode == native_api 时走沙箱原生文件接口：
        ``sbx.files.write(path, data: str|bytes|IO, request_timeout=<秒>)``，
        返回 WriteInfo。签名已核对（2026-12-20，只读签名），调用本身
        **待首次运行验证**。request_timeout 放宽到
        TRANSFER_REQUEST_TIMEOUT_SECONDS（开发包默认 60 秒，50 兆字节档可能
        不够，实测后回填）。

        transfer_mode == presigned_url 时按计划刻意不实现：对象存储桶还没就绪，
        签名链接通道（sbx.upload_url）的有效期与能否提前作废也待核实。调用方
        会收到 TrialError，报告把这一档判为"无法判定"，这是如实的试验结果。
        """
        if spec.transfer_mode != "native_api":
            raise TrialError("签名链接通道等对象存储桶就绪后实现")
        sbx = self._handle(spec.sandbox_id)
        with open(spec.local_path, "rb") as fh:
            data = fh.read()
        started = time.perf_counter()
        try:
            sbx.files.write(
                spec.remote_path,
                data,
                request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS,
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"上传文件到沙箱 {spec.sandbox_id}", exc) from exc
        duration_ms = int((time.perf_counter() - started) * 1000)
        sha256 = hashlib.sha256(data).hexdigest()
        return TransferResult(
            sha256=sha256,
            size_bytes=len(data),
            duration_ms=duration_ms,
        )

    def download(self, spec: TransferInput) -> TransferResult:
        """把沙箱内文件取回本地，返回传输耗时与 sha256。

        transfer_mode == native_api 时走沙箱原生文件接口：
        ``sbx.files.read(path, format='bytes', request_timeout=<秒>)`` 返回
        bytearray，写出本地文件。签名已核对（2026-12-20，只读签名），调用本身
        **待首次运行验证**。

        transfer_mode == presigned_url 通道刻意不实现，理由同 upload。
        """
        if spec.transfer_mode != "native_api":
            raise TrialError("签名链接通道等对象存储桶就绪后实现")
        sbx = self._handle(spec.sandbox_id)
        started = time.perf_counter()
        try:
            data = bytes(
                sbx.files.read(
                    spec.remote_path,
                    format="bytes",
                    request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS,
                )
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"从沙箱 {spec.sandbox_id} 下载文件", exc) from exc
        duration_ms = int((time.perf_counter() - started) * 1000)
        with open(spec.local_path, "wb") as fh:
            fh.write(data)
        sha256 = hashlib.sha256(data).hexdigest()
        return TransferResult(
            sha256=sha256,
            size_bytes=len(data),
            duration_ms=duration_ms,
        )

    def pause(self, spec: SandboxIdInput) -> None:
        """显式暂停（深休眠）一个沙箱。

        开发包对应方法：``sbx.pause(keep_memory=True)``，返回 bool；签名已核对
        （2026-12-20），调用本身**待首次运行验证**。开发包对"已暂停"返回
        False（HTTP 409），对"沙箱不存在"抛 NotFoundException——两者都不算
        试验失败：已暂停等于暂停成功，不存在视为异常由上层如实记录。
        待核实：阿里云这一侧暂停后是否真的不计费（深休眠）、恢复要多久——
        这决定成本试验能不能跑。
        """
        sbx = self._handle(spec.sandbox_id)
        try:
            sbx.pause(keep_memory=True)
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"暂停沙箱 {spec.sandbox_id}", exc) from exc

    def resume(self, spec: SandboxIdInput) -> SandboxHandle:
        """恢复一个已暂停的沙箱，返回句柄。

        开发包对应方法：``Sandbox.connect(sandbox_id, api_key=, api_url=,
        domain=)``（类形式；暂停中的沙箱会在 connect 时自动恢复）。签名已核对
        （2026-12-20），调用本身**待首次运行验证**。恢复成功后把新句柄放入
        缓存（同一个 sandbox_id 对应新连接），并返回同 id 的句柄。
        待核实：恢复耗时怎么测（本试验由 measure_cold_start 计时）、是否返回
        新句柄。
        """
        module, _ = self._sdk()
        conn = self._connection()
        try:
            sbx = module.Sandbox.connect(
                spec.sandbox_id,
                api_key=conn.api_key,
                api_url=conn.api_url,
                domain=conn.domain,
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"恢复沙箱 {spec.sandbox_id}", exc) from exc
        self._sandboxes[spec.sandbox_id] = sbx
        return SandboxHandle(
            sandbox_id=spec.sandbox_id,
            provider=self.name,
            region=self._require_region(),
            created_at=_utc_now_iso(),
        )

    def destroy(self, spec: SandboxIdInput) -> None:
        """销毁沙箱并释放对应资源；对已不存在的沙箱幂等成功。

        开发包对应方法：``Sandbox.kill(sandbox_id, api_key=, api_url=,
        domain=)``（类形式，按 ID 直接删除）。2026-12-20 已在测试机实测
        （实例形式 sbx.kill()）。用类形式而不是先重连再删：删除不需要活句柄，
        直接按 ID 调用还能避免"为了删一个暂停中的沙箱先把它恢复回来"。
        开发包对"沙箱不存在"返回 False（HTTP 404），视为删除成功——destroy
        是试验的最后一步保护，重复调用不应该报错。
        """
        module, _ = self._sdk()
        conn = self._connection()
        try:
            killed = module.Sandbox.kill(
                spec.sandbox_id,
                api_key=conn.api_key,
                api_url=conn.api_url,
                domain=conn.domain,
            )
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"销毁沙箱 {spec.sandbox_id}", exc) from exc
        finally:
            # 无论删除成败，本进程不再持有这个实例的句柄。
            self._sandboxes.pop(spec.sandbox_id, None)
        # killed 为 False 表示沙箱本来就不存在：幂等成功，不抛错。

    def status(self, spec: SandboxIdInput) -> SandboxStatus:
        """查询沙箱当前状态。

        开发包对应方法：``sbx.get_info()``，返回 SandboxInfo（sandbox_id、
        template_id、state、cpu_count、memory_mb、allow_internet_access、
        started_at、end_at 等）。2026-12-20 已在测试机实测（state 取值
        running/paused）。raw 保留这些原始字段备查（值都转成文本，保证能
        JSON 落盘）。待核实：state 的枚举取值在阿里云侧是否齐全。
        """
        sbx = self._handle(spec.sandbox_id)
        try:
            info = sbx.get_info()
        except TrialError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise self._wrap_failure(f"查询沙箱 {spec.sandbox_id} 状态", exc) from exc
        raw = {
            "sandbox_id": _status_text(getattr(info, "sandbox_id", "")),
            "template_id": _status_text(getattr(info, "template_id", "")),
            "state": _status_text(getattr(info, "state", "")),
            "cpu_count": getattr(info, "cpu_count", None),
            "memory_mb": getattr(info, "memory_mb", None),
            "allow_internet_access": getattr(info, "allow_internet_access", None),
            "started_at": _status_text(getattr(info, "started_at", "")),
            "end_at": _status_text(getattr(info, "end_at", "")),
        }
        return SandboxStatus(state=raw["state"], raw=raw)
