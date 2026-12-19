package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;

/**
 * 严格回测引擎。下单校验不通过时抛 {@link LotSizeRejectedException}。
 */
public interface StrictBacktestEngine {

    void validateOrder(String symbol, OrderSide side, BigDecimal quantity, BigDecimal availableQuantity);

    StrictBacktestResult execute(BacktestEngineInput input);
}
