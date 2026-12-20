"""测试引导：把 pythonSandboxService 目录塞进 sys.path。

trials 是 pythonSandboxService 下的一个包，但 pytest 的工作目录通常是仓库
根目录，直接 ``import trials`` 会失败。这个 conftest 把服务根目录（本文件
向上两级：tests → trials → pythonSandboxService）插到 sys.path 最前面，
保证无论从哪里启动 pytest 都能导入 trials。

注意：本目录下的测试文件统一命名为 check_*.py（而不是 test_*.py），原因是
pythonSandboxService/ 整个目录是服务的构建上下文，如果有人在服务根目录里
随手跑一次默认的 pytest，test_*.py 会被收集进去、混进服务自己的单元测试；
check_*.py 在默认收集规则下不会被收集。运行本目录测试必须显式指定收集规则：
conda run -n af-sandbox-scratch python -m pytest -o python_files=check_*.py pythonSandboxService/trials/tests -q
"""

import sys
from pathlib import Path

_SERVICE_ROOT = Path(__file__).resolve().parents[2]
if str(_SERVICE_ROOT) not in sys.path:
    sys.path.insert(0, str(_SERVICE_ROOT))
