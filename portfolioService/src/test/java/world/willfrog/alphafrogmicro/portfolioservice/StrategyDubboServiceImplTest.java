package world.willfrog.alphafrogmicro.portfolioservice;

import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.portfolio.idl.StrategyBacktestRunCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.CandidateIndicatorCatalog;
import world.willfrog.alphafrogmicro.portfolioservice.service.StrategyService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class StrategyDubboServiceImplTest {

    @Mock
    private StrategyService strategyService;

    private StrategyDubboServiceImpl dubboService;

    @BeforeEach
    void setUp() {
        dubboService = new StrategyDubboServiceImpl(strategyService, new CandidateIndicatorCatalog());
    }

    @Test
    void paramsJsonLongerThan8000Rejected() {
        String paramsJson = "a".repeat(8001);
        StrategyBacktestRunCreateRequest request = StrategyBacktestRunCreateRequest.newBuilder()
                .setUserId("user-1")
                .setStrategyId(1L)
                .setStartDate("2026-01-05")
                .setEndDate("2026-09-28")
                .setParamsJson(paramsJson)
                .setDecisionTime("2026-09-28T15:30:00+08:00")
                .build();

        RpcException ex = assertThrows(RpcException.class, () -> dubboService.backtestRunCreate(request));
        assertEquals(RpcException.BIZ_EXCEPTION, ex.getCode());
        String[] payload = PortfolioRpcMarkers.parseBizPayload(ex.getMessage());
        assertEquals("400", payload[0]);
        assertEquals("参数格式错误", payload[1]);
        verify(strategyService, never()).createBacktestRun(anyLong(), anyString(), any());
    }
}
