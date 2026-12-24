package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultMetricCalculationService;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricCalculationService;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricServiceUnavailableException;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioMetricsServiceImplTest {

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private MetricCalculationService metricCalculationService;
    @Mock
    private ValuationService valuationService;

    private PortfolioMetricsServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PortfolioMetricsServiceImpl(portfolioMapper, metricCalculationService, valuationService);
    }

    @Test
    void missingPortfolioReturnsNotFoundCopy() {
        when(portfolioMapper.findByIdAndUser(9L, "u")).thenReturn(null);

        BizException error = assertThrows(
                BizException.class, () -> service.metrics(9L, "u", "2026-01-05", "2026-09-28", null));

        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals("组合不存在或不属于当前用户", error.getMessage());
        verify(metricCalculationService, never()).firstStepPortfolioMetrics(any(), any());
    }

    @Test
    void invertedRangeRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-09-28", "2026-01-05", null));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("结束日期不得早于开始日期", error.getMessage());
        verify(portfolioMapper, never()).findByIdAndUser(any(), any());
    }

    @Test
    void unreadableDateRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "20260105", "2026-09-28", null));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("日期格式应为 yyyy-MM-dd", error.getMessage());
    }

    @Test
    void blankDateRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", " ", "2026-09-28", null));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("日期格式应为 yyyy-MM-dd", error.getMessage());
    }

    @Test
    void trailingCharactersRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-01-05xyz", "2026-09-28", null));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("日期格式应为 yyyy-MM-dd", error.getMessage());
    }

    @Test
    void missingUserRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, " ", "2026-01-05", "2026-09-28", null));

        assertEquals(ResponseCode.UNAUTHORIZED, error.getCode());
        assertEquals("未登录或用户不存在", error.getMessage());
        verify(portfolioMapper, never()).findByIdAndUser(any(), any());
    }

    @Test
    void unknownSiloRejectedBeforeAnyLookup() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-01-05", "2026-09-28", "OTHER"));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("分仓只支持手动分仓或纪律分仓", error.getMessage());
        verify(valuationService, never()).valuate(any(), any(), any(), any());
    }

    @Test
    void calculationUnavailableMappedTo503() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(new PortfolioPo());
        when(metricCalculationService.firstStepPortfolioMetrics(any(), any()))
                .thenThrow(new MetricServiceUnavailableException("quote down"));

        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-01-05", "2026-09-28", null));

        assertEquals(ResponseCode.SERVICE_UNAVAILABLE, error.getCode());
        assertEquals("行情服务或计算服务不可用", error.getMessage());
    }

    @Test
    void ledgerFieldsFilledFromBeginAndEndValuation() {
        service = new PortfolioMetricsServiceImpl(portfolioMapper, new DefaultMetricCalculationService(), valuationService);
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(new PortfolioPo());
        when(valuationService.valuate(1L, "u", "2026-01-05", "MANUAL"))
                .thenReturn(valuation("1000.00", "300.00", "700.00"));
        when(valuationService.valuate(1L, "u", "2026-09-28", "MANUAL"))
                .thenReturn(valuation("1100.00", "300.00", "800.00"));

        MetricsResponse response = service.metrics(1L, "u", "2026-01-05", "2026-09-28", "MANUAL");

        assertEquals("0.1000", response.getReturnPct());
        assertEquals("100.00", response.getProfit());
        assertEquals("1000.00", response.getBeginNetValue());
        assertEquals("1100.00", response.getEndNetValue());
        assertEquals("0.2727", response.getCashRatio());
        assertEquals("0.7273", response.getPositionRatio());
        // 波动率、最大回撤、距上次调仓天数仍由计算服务给，这一版还是空并带原因。
        assertEquals("", response.getVolatility());
        assertEquals("", response.getMaxDrawdown());
        assertEquals("", response.getDaysSinceLastRebalance());
        assertEquals(3, response.getFieldReasons().size());
        assertEquals(DefaultMetricCalculationService.REASON_CASH_AND_HISTORY,
                response.getFieldReasons().get("volatility"));
        assertEquals(DefaultMetricCalculationService.REASON_REBALANCE,
                response.getFieldReasons().get("days_since_last_rebalance"));
        assertEquals(DefaultMetricCalculationService.NOTE + "。" + PortfolioMetricsServiceImpl.LEDGER_NOTE,
                response.getNote());
    }

    @Test
    void beginValueZeroLeavesReturnEmptyWithReason() {
        MetricsResponse base = new DefaultMetricCalculationService()
                .firstStepPortfolioMetrics(java.time.LocalDate.parse("2026-01-05"), java.time.LocalDate.parse("2026-01-06"));

        MetricsResponse response = PortfolioMetricsServiceImpl.fill(
                base, valuation("0.00", "0.00", "0.00"), valuation("500.00", "500.00", "0.00"));

        assertEquals("", response.getReturnPct());
        assertEquals(PortfolioMetricsServiceImpl.REASON_BEGIN_ZERO, response.getFieldReasons().get("return_pct"));
        assertEquals("500.00", response.getProfit());
        assertEquals("0.00", response.getBeginNetValue());
        assertEquals("1.0000", response.getCashRatio());
        assertEquals("0.0000", response.getPositionRatio());
    }

    @Test
    void endValueZeroLeavesRatiosEmptyWithReason() {
        MetricsResponse base = new DefaultMetricCalculationService()
                .firstStepPortfolioMetrics(java.time.LocalDate.parse("2026-01-05"), java.time.LocalDate.parse("2026-01-06"));

        MetricsResponse response = PortfolioMetricsServiceImpl.fill(
                base, valuation("500.00", "500.00", "0.00"), valuation("0.00", "0.00", "0.00"));

        assertEquals("-1.0000", response.getReturnPct());
        assertEquals("", response.getCashRatio());
        assertEquals("", response.getPositionRatio());
        assertEquals(PortfolioMetricsServiceImpl.REASON_NET_VALUE_ZERO, response.getFieldReasons().get("cash_ratio"));
        assertEquals(PortfolioMetricsServiceImpl.REASON_NET_VALUE_ZERO, response.getFieldReasons().get("position_ratio"));
    }

    @Test
    void multiCurrencyLeavesLedgerFieldsEmptyAndExplains() {
        MetricsResponse base = new DefaultMetricCalculationService()
                .firstStepPortfolioMetrics(java.time.LocalDate.parse("2026-01-05"), java.time.LocalDate.parse("2026-01-06"));

        MetricsResponse response = PortfolioMetricsServiceImpl.fill(base, ValuationResponse.builder().build(), ValuationResponse.builder().build());

        assertEquals("", response.getReturnPct());
        assertEquals("", response.getCashRatio());
        assertEquals("", response.getPositionRatio());
        assertEquals("", response.getBeginNetValue());
        assertEquals("", response.getEndNetValue());
        assertEquals("", response.getProfit());
        for (String field : new String[]{"return_pct", "cash_ratio", "position_ratio",
                "begin_net_value", "end_net_value", "profit"}) {
            assertEquals(PortfolioMetricsServiceImpl.REASON_MULTI_CURRENCY, response.getFieldReasons().get(field), field);
        }
        assertTrue(response.getNote().endsWith(PortfolioMetricsServiceImpl.LEDGER_NOTE));
    }

    private static ValuationResponse valuation(String netValue, String cash, String market) {
        return ValuationResponse.builder()
                .silo("MANUAL")
                .currency("CNY")
                .multiCurrencyMixed(false)
                .netValue(new BigDecimal(netValue))
                .cashBalance(new BigDecimal(cash))
                .totalValue(new BigDecimal(market))
                .build();
    }
}
