package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultBacktestCostSettings;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.impl.StrategyServiceImpl;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

/**
 * 这两个服务类各有两个构造函数。Spring 6.1 在未标注 {@code @Autowired} 时无法选定构造函数。
 */
class BacktestSpringConstructionTest {

    @Test
    void springCreatesLifecycleAndStrategyService() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(StrategyBacktestRunMapper.class, () -> mock(StrategyBacktestRunMapper.class));
            context.registerBean(StrategyNavMapper.class, () -> mock(StrategyNavMapper.class));
            context.registerBean(StrategyDefinitionMapper.class, () -> mock(StrategyDefinitionMapper.class));
            context.registerBean(StrategyTargetMapper.class, () -> mock(StrategyTargetMapper.class));
            context.registerBean(PortfolioMapper.class, () -> mock(PortfolioMapper.class));
            context.registerBean(PortfolioSiloService.class, () -> mock(PortfolioSiloService.class));
            context.registerBean(StrategyBacktestPublisher.class, () -> mock(StrategyBacktestPublisher.class));
            context.registerBean(DefaultBacktestCostSettings.class, DefaultBacktestCostSettings::new);
            context.registerBean(PlatformTransactionManager.class, BacktestSpringConstructionTest::noopTransactionManager);
            context.register(BacktestRunLifecycle.class, StrategyServiceImpl.class);
            context.refresh();

            assertNotNull(context.getBean(BacktestRunLifecycle.class));
            assertNotNull(context.getBean(StrategyServiceImpl.class));
        }
    }

    private static PlatformTransactionManager noopTransactionManager() {
        return new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
            }
        };
    }
}
