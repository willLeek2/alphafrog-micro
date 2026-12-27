package world.willfrog.alphafrogmicro.portfolioservice;

import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.MetricsRequest;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultMetricCalculationService;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;
import world.willfrog.alphafrogmicro.portfolioservice.service.impl.PortfolioMetricsServiceImpl;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotFreezeSupport;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotService;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioDubboMetricsTest {

    @Mock
    private PortfolioService portfolioService;
    @Mock
    private HoldingService holdingService;
    @Mock
    private TradeService tradeService;
    @Mock
    private ValuationService valuationService;
    @Mock
    private PortfolioMetricsService portfolioMetricsService;
    @Mock
    private MarketQuotePort marketQuotePort;
    @Mock
    private PortfolioSiloService siloService;
    @Mock
    private CashFlowService cashFlowService;
    @Mock
    private TradeBatchImportService tradeBatchImportService;
    @Mock
    private DisciplineRuleService disciplineRuleService;
    @Mock
    private DisciplineCheckService disciplineCheckService;
    @Mock
    private ResultSnapshotService resultSnapshotService;
    @Mock
    private ResultSnapshotFreezeSupport freezeSupport;

    private PortfolioDubboServiceImpl dubboService;

    @BeforeEach
    void setUp() {
        dubboService = new PortfolioDubboServiceImpl(
                portfolioService,
                holdingService,
                tradeService,
                valuationService,
                portfolioMetricsService,
                marketQuotePort,
                siloService,
                cashFlowService,
                tradeBatchImportService,
                disciplineRuleService,
                disciplineCheckService,
                resultSnapshotService,
                freezeSupport);
    }

    @Test
    void firstStepFieldsForwardedAsEmptyStrings() {
        MetricsResponse dto = new DefaultMetricCalculationService()
                .firstStepPortfolioMetrics(LocalDate.parse("2026-01-05"), LocalDate.parse("2026-09-28"));
        when(portfolioMetricsService.metrics(1L, "u", "2026-01-05", "2026-09-28", "")).thenReturn(dto);

        world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse response = dubboService.metrics(
                MetricsRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setFrom("2026-01-05")
                        .setTo("2026-09-28")
                        .build());

        assertEquals("", response.getReturnPct());
        assertEquals("", response.getVolatility());
        assertEquals("", response.getMaxDrawdown());
        assertEquals("", response.getCashRatio());
        assertEquals("", response.getPositionRatio());
        assertEquals("", response.getDaysSinceLastRebalance());
        assertEquals(DefaultMetricCalculationService.NOTE, response.getNote());
        assertEquals(6, response.getFieldReasonsCount());
        assertEquals(
                DefaultMetricCalculationService.REASON_CASH_AND_HISTORY,
                response.getFieldReasonsOrThrow("return_pct"));
    }

    @Test
    void notFoundWrappedAsBizRpc() {
        when(portfolioMetricsService.metrics(1L, "u", "2026-01-05", "2026-09-28", ""))
                .thenThrow(new BizException(
                        ResponseCode.DATA_NOT_FOUND, PortfolioMetricsServiceImpl.NOT_FOUND_MESSAGE));

        RpcException ex = assertThrows(
                RpcException.class,
                () -> dubboService.metrics(MetricsRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setFrom("2026-01-05")
                        .setTo("2026-09-28")
                        .build()));

        assertEquals(RpcException.BIZ_EXCEPTION, ex.getCode());
        String[] payload = PortfolioRpcMarkers.parseBizPayload(ex.getMessage());
        assertEquals("404", payload[0]);
        assertEquals(PortfolioMetricsServiceImpl.NOT_FOUND_MESSAGE, payload[1]);
    }

    @Test
    void emptyFieldReasonsMapStillSerializesSixKeysFromService() {
        Map<String, String> reasons = new LinkedHashMap<>();
        reasons.put("return_pct", "依赖组合 01 现金账本与历史估值尚未就绪");
        MetricsResponse dto = MetricsResponse.builder()
                .returnPct("")
                .volatility("")
                .maxDrawdown("")
                .cashRatio("")
                .positionRatio("")
                .daysSinceLastRebalance("")
                .fromDate("2026-01-05")
                .toDate("2026-09-28")
                .note("口径")
                .fieldReasons(reasons)
                .build();
        when(portfolioMetricsService.metrics(1L, "u", "2026-01-05", "2026-09-28", "")).thenReturn(dto);

        world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse response = dubboService.metrics(
                MetricsRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setFrom("2026-01-05")
                        .setTo("2026-09-28")
                        .build());

        assertEquals(1, response.getFieldReasonsCount());
        assertEquals("口径", response.getNote());
    }

    @Test
    void siloAndLedgerFieldsForwarded() {
        MetricsResponse dto = MetricsResponse.builder()
                .returnPct("0.1000")
                .cashRatio("0.2727")
                .positionRatio("0.7273")
                .beginNetValue("1000.00")
                .endNetValue("1100.00")
                .profit("100.00")
                .build();
        when(portfolioMetricsService.metrics(1L, "u", "2026-01-05", "2026-09-28", "MANUAL")).thenReturn(dto);

        world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse response = dubboService.metrics(
                MetricsRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setFrom("2026-01-05")
                        .setTo("2026-09-28")
                        .setSilo("MANUAL")
                        .build());

        assertEquals("0.1000", response.getReturnPct());
        assertEquals("0.2727", response.getCashRatio());
        assertEquals("0.7273", response.getPositionRatio());
        assertEquals("1000.00", response.getBeginNetValue());
        assertEquals("1100.00", response.getEndNetValue());
        assertEquals("100.00", response.getProfit());
        verify(portfolioMetricsService).metrics(eq(1L), eq("u"), eq("2026-01-05"), eq("2026-09-28"), eq("MANUAL"));
    }

    @Test
    void listPortfolioSilosReturnsSnapshotsWithCashAndNetValue() {
        when(siloService.snapshots(1L, "u", "2026-09-28")).thenReturn(java.util.List.of(
                SiloSnapshot.builder()
                        .portfolioId(1L)
                        .silo("MANUAL")
                        .currency("CNY")
                        .cashBalance(new java.math.BigDecimal("300.00"))
                        .marketValue(new java.math.BigDecimal("700.00"))
                        .netValue(new java.math.BigDecimal("1000.00"))
                        .valuationDate("2026-09-28")
                        .multiCurrencyMixed(false)
                        .build()));

        world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosResponse response = dubboService.listPortfolioSilos(
                ListPortfolioSilosRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setDate("2026-09-28")
                        .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("MANUAL", response.getItems(0).getSilo());
        assertEquals("300.00", response.getItems(0).getCashBalance());
        assertEquals("1000.00", response.getItems(0).getNetValue());
    }
}
