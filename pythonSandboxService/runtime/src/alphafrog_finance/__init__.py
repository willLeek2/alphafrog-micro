# === work-package-B (ccqwen) ===
"""alphafrog_finance — sandbox finance metric library (work package B, Spec §6).

Public surface (frozen for 1.x, apiCompatRange >=1.0.0,<2.0.0; see the package
API inventory): 18 metric functions, ``FinanceMetricResult``, ``report``,
``report_custom``, plus check helpers.

Import forms that must keep working (Spec §2.3):
    from alphafrog_finance import cagr
    from alphafrog_finance.reporting import report
"""
from .checks import (
    check_cagr,
    check_finite,
    check_sharpe,
    check_shape_1d,
    check_unit,
    check_volatility,
)
from .metrics import (
    ah_premium,
    annualized_volatility,
    cagr,
    cb_daily_return,
    cb_premium,
    dividend_yield,
    drawdown_sortino_calmar,
    dupont_roe,
    etf_adj_return,
    forward_pe_peg,
    free_float_turnover,
    fund_accum_nav_return,
    index_pe_pb,
    moving_average,
    price_momentum,
    price_to_book,
    rolling_pe,
    sharpe,
)
from .models import FinanceMetricResult
from .reporting import MARKER, report, report_custom

__version__ = "1.0.0"
__api_version__ = "1.0"

__all__ = [
    "cagr",
    "annualized_volatility",
    "sharpe",
    "rolling_pe",
    "price_to_book",
    "index_pe_pb",
    "dividend_yield",
    "free_float_turnover",
    "dupont_roe",
    "forward_pe_peg",
    "price_momentum",
    "moving_average",
    "etf_adj_return",
    "fund_accum_nav_return",
    "cb_daily_return",
    "drawdown_sortino_calmar",
    "cb_premium",
    "ah_premium",
    "FinanceMetricResult",
    "report",
    "report_custom",
    "MARKER",
    "check_cagr",
    "check_finite",
    "check_sharpe",
    "check_shape_1d",
    "check_unit",
    "check_volatility",
    "__version__",
    "__api_version__",
]
