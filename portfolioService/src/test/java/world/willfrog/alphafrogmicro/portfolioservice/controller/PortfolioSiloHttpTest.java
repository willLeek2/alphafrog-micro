package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.handler.GlobalExceptionHandler;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 分仓相关的三个新接口和分仓参数的透传。 */
class PortfolioSiloHttpTest {

    private PortfolioSiloService siloService;
    private CashFlowService cashFlowService;
    private TradeBatchImportService tradeBatchImportService;
    private ValuationService valuationService;
    private HoldingService holdingService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        siloService = mock(PortfolioSiloService.class);
        cashFlowService = mock(CashFlowService.class);
        tradeBatchImportService = mock(TradeBatchImportService.class);
        valuationService = mock(ValuationService.class);
        holdingService = mock(HoldingService.class);
        PortfolioController controller = new PortfolioController(
                mock(PortfolioService.class),
                holdingService,
                mock(TradeService.class),
                valuationService,
                mock(PortfolioMetricsService.class),
                mock(MarketQuotePort.class),
                siloService,
                cashFlowService,
                tradeBatchImportService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void silosEndpointReturnsBothSnapshotsWithCashAndNetValue() throws Exception {
        when(siloService.snapshots(1L, "u", "2026-09-28")).thenReturn(List.of(
                snapshot("MANUAL", "300.00", "700.00", "1000.00"),
                snapshot("DISCIPLINE", "50.00", "25.00", "75.00")));

        mockMvc.perform(get("/api/portfolios/1/silos")
                        .header("X-User-Id", "u")
                        .param("date", "2026-09-28")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].silo").value("MANUAL"))
                .andExpect(jsonPath("$.data[0].cashBalance").value(300.00))
                .andExpect(jsonPath("$.data[0].netValue").value(1000.00))
                .andExpect(jsonPath("$.data[1].silo").value("DISCIPLINE"))
                .andExpect(jsonPath("$.data[1].marketValue").value(25.00));
    }

    @Test
    void siloAndDateParamsAreForwardedToValuationAndHoldings() throws Exception {
        when(siloService.snapshots(eq(1L), eq("u"), any())).thenReturn(List.of());

        mockMvc.perform(get("/api/portfolios/1/silos").header("X-User-Id", "u"))
                .andExpect(status().isOk());
        verify(siloService).snapshots(1L, "u", null);

        mockMvc.perform(get("/api/portfolios/1/valuation")
                        .header("X-User-Id", "u")
                        .param("silo", "DISCIPLINE")
                        .param("date", "2026-09-28"))
                .andExpect(status().isOk());
        verify(valuationService).valuate(1L, "u", "2026-09-28", "DISCIPLINE");

        mockMvc.perform(get("/api/portfolios/1/holdings").header("X-User-Id", "u").param("silo", "MANUAL"))
                .andExpect(status().isOk());
        verify(holdingService).listHoldings(1L, "u", "MANUAL");
    }

    @Test
    void cashFlowBodyIsForwardedAndTheSiloRuleComesFromTheService() throws Exception {
        when(cashFlowService.createDeposit(eq(1L), eq("u"), any())).thenAnswer(invocation -> {
            CashFlowCreateRequest request = invocation.getArgument(2);
            if (request.getSilo() == null || request.getSilo().isBlank()) {
                throw new BizException(ResponseCode.PARAM_ERROR, "请选择分仓");
            }
            return CashFlowResponse.builder().id(5L).portfolioId(1L).silo(request.getSilo()).direction("CASH_IN")
                    .amount(request.getAmount()).currency("CNY").businessDate(request.getBusinessDate())
                    .source("DEPOSIT").build();
        });

        mockMvc.perform(post("/api/portfolios/1/cash-flows")
                        .header("X-User-Id", "u")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"silo\":\"MANUAL\",\"amount\":1000,\"businessDate\":\"2026-09-28\"}")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(5))
                .andExpect(jsonPath("$.data.silo").value("MANUAL"))
                .andExpect(jsonPath("$.data.direction").value("CASH_IN"));

        mockMvc.perform(post("/api/portfolios/1/cash-flows")
                        .header("X-User-Id", "u")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请选择分仓"));
    }

    @Test
    void batchImportForwardsTheWholeRequestAndEmptyItemsIsABusiness400() throws Exception {
        when(tradeBatchImportService.importBatch(eq(1L), eq("u"), any()))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, "请填写至少一笔交易"));

        mockMvc.perform(post("/api/portfolios/1/trades:batch")
                        .header("X-User-Id", "u")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[]}")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请填写至少一笔交易"));
        verify(tradeBatchImportService).importBatch(eq(1L), eq("u"), any());
    }

    private static SiloSnapshot snapshot(String silo, String cash, String market, String net) {
        return SiloSnapshot.builder()
                .portfolioId(1L)
                .silo(silo)
                .currency("CNY")
                .cashBalance(new BigDecimal(cash))
                .marketValue(new BigDecimal(market))
                .netValue(new BigDecimal(net))
                .valuationDate("2026-09-28")
                .multiCurrencyMixed(false)
                .build();
    }
}
