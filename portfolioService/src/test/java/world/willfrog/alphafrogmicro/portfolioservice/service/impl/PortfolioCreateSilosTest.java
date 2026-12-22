package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultBacktestCostSettings;
import world.willfrog.alphafrogmicro.portfolioservice.backtest.StrategyBacktestPublisher;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.StrategyCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.StrategyResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 建普通组合和建策略组合都在同一事务里建两个分仓；分仓建不出来时整个建组合失败。 */
@ExtendWith(MockitoExtension.class)
class PortfolioCreateSilosTest {

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private PortfolioSiloService siloService;
    @Mock
    private StrategyDefinitionMapper strategyDefinitionMapper;
    @Mock
    private StrategyTargetMapper strategyTargetMapper;
    @Mock
    private StrategyBacktestRunMapper strategyBacktestRunMapper;
    @Mock
    private StrategyNavMapper strategyNavMapper;
    @Mock
    private StrategyBacktestPublisher backtestPublisher;
    @Mock
    private DefaultBacktestCostSettings costSettings;

    private PortfolioServiceImpl portfolioService;
    private StrategyServiceImpl strategyService;

    @BeforeEach
    void setUp() {
        portfolioService = new PortfolioServiceImpl(portfolioMapper, new ObjectMapper(), siloService);
        strategyService = new StrategyServiceImpl(strategyDefinitionMapper, strategyTargetMapper, strategyBacktestRunMapper,
                strategyNavMapper, portfolioMapper, backtestPublisher, costSettings, new TransactionTemplate(), siloService);
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            PortfolioPo po = invocation.getArgument(0);
            po.setId(42L);
            return 1;
        }).when(portfolioMapper).insert(any(PortfolioPo.class));
    }

    @Test
    void creatingARealPortfolioAlsoCreatesBothSilos() {
        PortfolioCreateRequest request = new PortfolioCreateRequest();
        request.setName("我的组合");
        when(portfolioMapper.countActiveName("u", "我的组合")).thenReturn(0L);

        PortfolioResponse response = portfolioService.create("u", request);

        assertEquals(42L, response.getId());
        verify(siloService).createSilos(42L, "u");
    }

    @Test
    void creatingAStrategyPortfolioAlsoCreatesBothSilos() {
        StrategyCreateRequest request = new StrategyCreateRequest();
        request.setName("策略一");
        when(portfolioMapper.countActiveName("u", "策略一")).thenReturn(0L);

        StrategyResponse response = strategyService.create("u", request);

        assertEquals(42L, response.getPortfolioId());
        verify(siloService).createSilos(42L, "u");
        verify(strategyDefinitionMapper).insert(any(StrategyDefinitionPo.class));
    }

    @Test
    void whenSilosCannotBeCreatedTheStrategyIsNotWrittenEither() {
        StrategyCreateRequest request = new StrategyCreateRequest();
        request.setName("策略二");
        when(portfolioMapper.countActiveName("u", "策略二")).thenReturn(0L);
        org.mockito.Mockito.doThrow(new BizException(ResponseCode.SYSTEM_ERROR, "分仓写入失败"))
                .when(siloService).createSilos(42L, "u");

        assertThrows(BizException.class, () -> strategyService.create("u", request));

        verify(strategyDefinitionMapper, never()).insert(any(StrategyDefinitionPo.class));
    }

    @Test
    void duplicateNameIsRejectedBeforeAnyInsert() {
        when(portfolioMapper.countActiveName(anyString(), anyString())).thenReturn(1L);

        PortfolioCreateRequest request = new PortfolioCreateRequest();
        request.setName("重名");
        assertEquals(ResponseCode.DATA_EXIST, assertThrows(BizException.class,
                () -> portfolioService.create("u", request)).getCode());

        StrategyCreateRequest strategy = new StrategyCreateRequest();
        strategy.setName("重名");
        assertEquals("同名组合已存在", assertThrows(BizException.class,
                () -> strategyService.create("u", strategy)).getMessage());

        verify(portfolioMapper, never()).insert(any(PortfolioPo.class));
        verify(siloService, never()).createSilos(any(), anyString());
        assertEquals(List.of("MANUAL", "DISCIPLINE"),
                world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants.SILO_ORDER);
    }
}
