"""阿里云 Agent Sandbox（经 e2b 兼容开发包访问）的静态设置。

这些值只在进程启动时从环境变量读一次，与 Nacos 热配置无关：钥匙、地域、模板
属于机器配置，不随任务变化。分流比例与允许名单是热配置，见 ``nacos_config.py``。

安全约定：钥匙只保存在本对象的 ``api_key`` 字段里，该字段不进入 repr，不写日志，
不进任何异常消息；传输给开发包时按参数显式传入，不让开发包自己从环境变量读。
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field, replace

API_KEY_ENV_VAR = "E2B_API_KEY"
REGION_ENV_VAR = "AF_SANDBOX_ALIYUN_REGION"
TEMPLATE_ENV_VAR = "AF_SANDBOX_ALIYUN_TEMPLATE"
API_URL_ENV_VAR = "AF_SANDBOX_ALIYUN_API_URL"
DOMAIN_ENV_VAR = "AF_SANDBOX_ALIYUN_DOMAIN"
UPLOAD_MAX_BYTES_ENV_VAR = "AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES"

# 任务记录里标识「云端执行」的前缀。完整值形如 aliyun:cn-beijing:<模板名>，冻结在
# Task.runtime_image_ref，与本地任务的 Docker 镜像摘要（sha256:...）互不相交。
ALIYUN_IMAGE_PREFIX = "aliyun:"

# 云端文件接口单次请求的上限是 32 兆字节；开发包用 multipart 表单封装，会多出
# 边界与头部，所以安全阈值留 2 兆字节余量。
DEFAULT_UPLOAD_MAX_BYTES = 30 * 1024 * 1024

# 云沙箱内非特权执行用户的编号，与本地运行镜像的 alphafrog-sandbox 一致。下行同步
# 到宿主机的文件也规范成这个属主，这样同一运行的下一轮任务落回本地 Docker 时仍能改动。
CHILD_UID = 10000
CHILD_GID = 10001

# 文件传输给开发包的请求超时秒数。开发包默认 60 秒，接近上限的文件在慢网络下会
# 超过它，这里放宽到 300 秒。
TRANSFER_REQUEST_TIMEOUT_SECONDS = 300


def default_api_url(region: str) -> str:
    return f"https://api.{region}.sandbox.aliyuncs.com"


def default_domain(region: str) -> str:
    return f"{region}.sandbox.aliyuncs.com"


@dataclass(frozen=True)
class CloudSettings:
    """机器级的云端连接设置。``available`` 为假时所有任务都留在本地 Docker。"""

    api_key: str = field(repr=False)
    region: str
    template: str
    api_url: str
    domain: str
    upload_max_bytes: int = DEFAULT_UPLOAD_MAX_BYTES

    @property
    def available(self) -> bool:
        """钥匙、地域、模板三项齐全才允许云端执行。"""
        return bool(self.api_key and self.region and self.template)

    @property
    def image_ref(self) -> str:
        return f"{ALIYUN_IMAGE_PREFIX}{self.region}:{self.template}"

    def for_region_and_template(self, region: str, template: str) -> "CloudSettings":
        """任务记录里冻结的（地域, 模板）对应的设置。

        地域与当前配置相同时保留机器上显式配置的接口地址与域名；地域不同则按
        地域推导默认值——显式配置的地址只对配置时的地域有效。
        """
        if region == self.region:
            return replace(self, template=template)
        return replace(
            self,
            region=region,
            template=template,
            api_url=default_api_url(region),
            domain=default_domain(region),
        )


def parse_aliyun_image_ref(value: str) -> tuple[str, str] | None:
    """把 ``aliyun:<地域>:<模板>`` 拆成（地域, 模板）；不是这个形状就返回 None。"""
    if not value.startswith(ALIYUN_IMAGE_PREFIX):
        return None
    region, sep, template = value[len(ALIYUN_IMAGE_PREFIX):].partition(":")
    if not region or not sep or not template:
        return None
    return region, template


def _clean(value: str | None) -> str:
    return (value or "").strip()


def load_cloud_settings(environ: dict[str, str] | None = None) -> CloudSettings:
    """Read the machine-level cloud settings from the environment.

    缺任何一项都不报错：调用方按 ``available`` 决定是否留在本地 Docker。上传上限
    非法时退回默认值而不是让服务启动失败，因为云端只是可选后端。
    """
    env = os.environ if environ is None else environ
    region = _clean(env.get(REGION_ENV_VAR))
    template = _clean(env.get(TEMPLATE_ENV_VAR))
    api_url = _clean(env.get(API_URL_ENV_VAR)) or default_api_url(region)
    domain = _clean(env.get(DOMAIN_ENV_VAR)) or default_domain(region)
    raw_limit = _clean(env.get(UPLOAD_MAX_BYTES_ENV_VAR))
    try:
        upload_max_bytes = int(raw_limit) if raw_limit else DEFAULT_UPLOAD_MAX_BYTES
        if upload_max_bytes <= 0:
            raise ValueError
    except ValueError:
        upload_max_bytes = DEFAULT_UPLOAD_MAX_BYTES
    return CloudSettings(
        api_key=_clean(env.get(API_KEY_ENV_VAR)),
        region=region,
        template=template,
        api_url=api_url,
        domain=domain,
        upload_max_bytes=upload_max_bytes,
    )
