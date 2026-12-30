package world.willfrog.alphafrogmicro.portfolioservice;

import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.ListResultSnapshotsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradeBatchItemMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdatePortfolioSiloPayloadRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdatePortfolioSiloPayloadResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolio.idl.TradeMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesBatchCreateRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdateTradeRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeAutoDeposit;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchItemResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotFreezeSupport;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotService;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 组合服务把保存结果写成给网站网关的通信消息时，自动补记的入金不能丢：新增、修改、批量录入三条路都带上，没有补记时整段为空。
 */
@ExtendWith(MockitoExtension.class)
class PortfolioDubboServiceImplTest {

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
                resultSnapshotService,
                freezeSupport);
    }

    @Test
    void createCarriesTheAutoDepositToTheMessage() {
        when(tradeService.createTrades(eq(1L), eq("7"), any())).thenReturn(List.of(
                saved(9L, new BigDecimal("1000.000000"), 55L),
                saved(10L, null, null)));

        TradesCreateResponse response = dubboService.tradesCreate(TradesCreateRequest.newBuilder()
                .setUserId("7").setPortfolioId(1L)
                .addItems(TradeMessage.newBuilder().setSymbol("510300.SH").setEventType("BUY"))
                .build());

        assertTrue(response.getItems(0).hasAutoDeposit());
        assertEquals("1000.000000", response.getItems(0).getAutoDeposit().getAmount());
        assertEquals("CNY", response.getItems(0).getAutoDeposit().getCurrency());
        assertEquals(55L, response.getItems(0).getAutoDeposit().getFlowId());
        // 没有补记的成交整段为空，网关据此返回 null。
        assertFalse(response.getItems(1).hasAutoDeposit());
    }

    @Test
    void updateCarriesTheAutoDepositToTheMessage() {
        when(tradeService.updateTrade(eq(1L), eq("7"), eq(9L), any())).thenReturn(saved(9L, new BigDecimal("500.000000"), 56L));

        TradeMessage response = dubboService.updateTrade(UpdateTradeRequest.newBuilder()
                .setUserId("7").setPortfolioId(1L).setTradeId(9L)
                .setItem(TradeMessage.newBuilder().setSymbol("510300.SH").setEventType("BUY"))
                .build());

        assertTrue(response.hasAutoDeposit());
        assertEquals("500.000000", response.getAutoDeposit().getAmount());
        assertEquals(56L, response.getAutoDeposit().getFlowId());
    }

    @Test
    void batchImportCarriesTheAutoDepositOnEachRow() {
        when(tradeBatchImportService.importBatch(eq(1L), eq("7"), any())).thenReturn(TradeBatchCreateResponse.builder()
                .batchId("b1")
                .items(List.of(TradeBatchItemResult.builder().row(1).trade(saved(9L, null, null)).build(),
                        TradeBatchItemResult.builder().row(2).trade(saved(10L, new BigDecimal("1000.000000"), 57L)).build()))
                .build());

        TradesBatchCreateResponse response = dubboService.tradesBatchCreate(TradesBatchCreateRequest.newBuilder()
                .setUserId("7").setPortfolioId(1L)
                .addItems(TradeMessage.newBuilder().setSymbol("510300.SH").setEventType("BUY"))
                .build());

        TradeBatchItemMessage first = response.getItems(0);
        TradeBatchItemMessage second = response.getItems(1);
        assertFalse(first.getTrade().hasAutoDeposit());
        assertTrue(second.getTrade().hasAutoDeposit());
        assertEquals("1000.000000", second.getTrade().getAutoDeposit().getAmount());
        assertEquals(57L, second.getTrade().getAutoDeposit().getFlowId());
    }

    @Test
    void updatePortfolioSiloPayloadStoresFullJson() {
        doNothing().when(siloService).updatePayload(eq(1L), eq("u"), eq("DISCIPLINE"), eq("{\"latestRunId\":\"r1\"}"));

        UpdatePortfolioSiloPayloadResponse response = dubboService.updatePortfolioSiloPayload(
                UpdatePortfolioSiloPayloadRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .setSilo("DISCIPLINE")
                        .setPayloadJson("{\"latestRunId\":\"r1\"}")
                        .build());

        assertEquals("{\"latestRunId\":\"r1\"}", response.getPayloadJson());
        verify(siloService).updatePayload(1L, "u", "DISCIPLINE", "{\"latestRunId\":\"r1\"}");
    }

    @Test
    void listPortfolioSilosSerializesPayloadAsCompactJson() {
        when(siloService.snapshots(1L, "u", "")).thenReturn(List.of(
                SiloSnapshot.builder()
                        .portfolioId(1L)
                        .silo("DISCIPLINE")
                        .payload(Map.of("latestRunId", "r1"))
                        .build()));

        ListPortfolioSilosResponse response = dubboService.listPortfolioSilos(
                ListPortfolioSilosRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(1L)
                        .build());

        assertEquals("{\"latestRunId\":\"r1\"}", response.getItems(0).getPayloadJson());
    }

    @Test
    void snapshotExceptionKeepsErrorCodeInRpcPayload() {
        when(resultSnapshotService.list(eq(42L), eq("u"), eq(0), eq(0)))
                .thenThrow(ResultSnapshotException.notFound("组合不存在"));

        RpcException ex = assertThrows(RpcException.class, () ->
                dubboService.listResultSnapshots(ListResultSnapshotsRequest.newBuilder()
                        .setUserId("u")
                        .setPortfolioId(42L)
                        .build()));

        String[] payload = PortfolioRpcMarkers.parseBizPayload(ex.getMessage());
        assertEquals("404", payload[0]);
        assertEquals("组合不存在", payload[1]);
        assertEquals("PORTFOLIO_NOT_FOUND", payload[2]);
    }

    private static TradeResponse saved(Long id, BigDecimal autoDepositAmount, Long flowId) {
        TradeResponse.TradeResponseBuilder builder = TradeResponse.builder()
                .id(id).portfolioId(1L).symbol("510300.SH").symbolType("etf").currency("CNY")
                .eventType("BUY").quantity(new BigDecimal("100")).price(new BigDecimal("10"))
                .tradeDate("2024-01-03").silo("MANUAL");
        if (autoDepositAmount != null) {
            builder.autoDeposit(TradeAutoDeposit.builder().amount(autoDepositAmount).currency("CNY").flowId(flowId).build());
        }
        return builder.build();
    }
}
