package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.portfolioservice.handler.GlobalExceptionHandler;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;
import world.willfrog.alphafrogmicro.portfolioservice.service.impl.PortfolioMetricsServiceImpl;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PortfolioMetricsHttpTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        PortfolioMetricsServiceImpl metricsService = new PortfolioMetricsServiceImpl(
                mock(PortfolioMapper.class),
                (from, to) -> {
                    throw new IllegalStateException("should not calculate");
                },
                mock(ValuationService.class));
        PortfolioController controller = new PortfolioController(
                mock(PortfolioService.class),
                mock(HoldingService.class),
                mock(TradeService.class),
                mock(ValuationService.class),
                metricsService,
                mock(MarketQuotePort.class),
                mock(PortfolioSiloService.class),
                mock(CashFlowService.class),
                mock(TradeBatchImportService.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void missingFromReturnsBusiness400() throws Exception {
        mockMvc.perform(get("/api/portfolios/1/metrics")
                        .header("X-User-Id", "u")
                        .param("to", "2026-09-28")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("日期格式应为 yyyy-MM-dd"));
    }

    @Test
    void missingUserHeaderReturnsBusiness401() throws Exception {
        mockMvc.perform(get("/api/portfolios/1/metrics")
                        .param("from", "2026-01-05")
                        .param("to", "2026-09-28")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("未登录或用户不存在"));
    }
}
