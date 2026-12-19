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
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    private PortfolioMetricsServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PortfolioMetricsServiceImpl(portfolioMapper, metricCalculationService);
    }

    @Test
    void missingPortfolioReturnsNotFoundCopy() {
        when(portfolioMapper.findByIdAndUser(9L, "u")).thenReturn(null);

        BizException error = assertThrows(
                BizException.class, () -> service.metrics(9L, "u", "2026-01-05", "2026-09-28"));

        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals(PortfolioMetricsServiceImpl.NOT_FOUND_MESSAGE, error.getMessage());
        verify(metricCalculationService, never()).firstStepPortfolioMetrics(any(), any());
    }

    @Test
    void invertedRangeRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-09-28", "2026-01-05"));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioMetricsServiceImpl.RANGE_ORDER_MESSAGE, error.getMessage());
        verify(portfolioMapper, never()).findByIdAndUser(any(), any());
    }

    @Test
    void unreadableDateRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "20260105", "2026-09-28"));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioMetricsServiceImpl.DATE_FORMAT_MESSAGE, error.getMessage());
    }

    @Test
    void blankDateRejected() {
        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", " ", "2026-09-28"));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioMetricsServiceImpl.DATE_FORMAT_MESSAGE, error.getMessage());
    }

    @Test
    void calculationUnavailableMappedTo503() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(new PortfolioPo());
        when(metricCalculationService.firstStepPortfolioMetrics(any(), any()))
                .thenThrow(new MetricServiceUnavailableException("quote down"));

        BizException error = assertThrows(
                BizException.class, () -> service.metrics(1L, "u", "2026-01-05", "2026-09-28"));

        assertEquals(ResponseCode.SERVICE_UNAVAILABLE, error.getCode());
        assertEquals(PortfolioMetricsServiceImpl.UNAVAILABLE_MESSAGE, error.getMessage());
    }

    @Test
    void firstStepHappyPathKeepsEmptyMetricFields() {
        service = new PortfolioMetricsServiceImpl(portfolioMapper, new DefaultMetricCalculationService());
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(new PortfolioPo());

        MetricsResponse response = service.metrics(1L, "u", "2026-01-05", "2026-09-28");

        assertEquals("", response.getReturnPct());
        assertEquals("", response.getCashRatio());
        assertEquals("", response.getDaysSinceLastRebalance());
        assertEquals(6, response.getFieldReasons().size());
        assertEquals(DefaultMetricCalculationService.NOTE, response.getNote());
    }
}
