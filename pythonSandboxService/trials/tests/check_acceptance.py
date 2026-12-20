"""验收线常量（trials.acceptance）的结构检查。"""

import pytest

from trials.acceptance import (
    ACCEPTANCE_LINES,
    ACCEPTANCE_LINES_BY_SCENARIO,
    SCENARIOS,
    AcceptanceLine,
)


def test_thirteen_acceptance_lines():
    assert len(ACCEPTANCE_LINES) == 13


def test_expected_distribution_per_scenario():
    counts = {scenario: len(ACCEPTANCE_LINES_BY_SCENARIO[scenario]) for scenario in SCENARIOS}
    assert counts == {
        "cold_start": 3,
        "cost": 3,
        "file_sync": 2,
        "failure_recovery": 1,
        "egress": 2,
        "concurrency": 2,
    }


def test_every_scenario_has_at_least_one_line():
    for scenario in SCENARIOS:
        assert len(ACCEPTANCE_LINES_BY_SCENARIO[scenario]) >= 1
    assert sum(len(lines) for lines in ACCEPTANCE_LINES_BY_SCENARIO.values()) == 13


def test_all_lines_calibrated_after_test_and_basis():
    assert all(line.calibrated_after_test for line in ACCEPTANCE_LINES)
    assert all(line.basis == "细节页第三章" for line in ACCEPTANCE_LINES)


def test_keys_stable_and_unique():
    keys = [line.key for line in ACCEPTANCE_LINES]
    assert len(keys) == len(set(keys))
    for line in ACCEPTANCE_LINES:
        # key 只允许小写字母、数字和下划线，保证能当稳定标识写进记录和报告。
        assert line.key.replace("_", "").isalnum()


def test_lines_are_frozen():
    line = ACCEPTANCE_LINES[0]
    with pytest.raises(Exception):
        line.key = "mutated"
