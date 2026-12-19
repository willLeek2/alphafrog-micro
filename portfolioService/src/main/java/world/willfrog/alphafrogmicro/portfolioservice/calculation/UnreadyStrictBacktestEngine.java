package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;

/**
 * 严格回测引擎的占位实现。不注册为 Spring bean，由生命周期服务在消费时直接构造。
 */
public class UnreadyStrictBacktestEngine implements StrictBacktestEngine {

    public UnreadyStrictBacktestEngine() {
    }

    @Override
    public void validateOrder(String symbol, OrderSide side, BigDecimal quantity, BigDecimal availableQuantity) {
        // 占位实现不校验手数；execute 也不会调用本方法。
    }

    @Override
    public StrictBacktestResult execute(BacktestEngineInput input) {
        throw new EngineNotReadyException(EngineNotReadyException.DEFAULT_REASON);
    }
}
