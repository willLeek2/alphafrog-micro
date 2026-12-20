"""场景 → 测量模块 的注册表。

run_trial 按命令行 --scenario 从这里取模块并调用其 run()。每个测量模块必须
定义 SCENARIO、plan()、run() 三个成员；SCENARIO 必须与验收线场景标识一致。
"""

from __future__ import annotations

from types import ModuleType

from trials import (
    measure_cold_start,
    measure_concurrency,
    measure_cost,
    measure_egress,
    measure_failure_recovery,
    measure_file_sync,
)

MEASURES: dict[str, ModuleType] = {
    measure_cold_start.SCENARIO: measure_cold_start,
    measure_cost.SCENARIO: measure_cost,
    measure_file_sync.SCENARIO: measure_file_sync,
    measure_failure_recovery.SCENARIO: measure_failure_recovery,
    measure_egress.SCENARIO: measure_egress,
    measure_concurrency.SCENARIO: measure_concurrency,
}
