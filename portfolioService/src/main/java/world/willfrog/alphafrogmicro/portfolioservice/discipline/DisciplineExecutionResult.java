package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;

import java.math.BigDecimal;
import java.util.List;

/**
 * 规则写入的结果：每条指令是否成交、没成交的原因码与说明、成交后的流水号和该币种的现金余额；after 是纪律分仓写入后的快照。
 * 跳过原因码：INVALID_SYMBOL_TYPE、LOT_SIZE_INVALID、PRICE_OUT_OF_RANGE、NAV_NOT_AVAILABLE、NOT_TRADABLE、
 * CASH_INSUFFICIENT、HOLDING_INSUFFICIENT、INVALID_ORDER（指令本身不完整）。只有数据库或行情故障才抛异常，由同一事务整体回滚。
 */
public record DisciplineExecutionResult(
        List<OrderResult> orders,
        SiloSnapshot after
) {
    public record OrderResult(
            String clientOrderRef,
            boolean executed,
            String skipReasonCode,
            String skipReason,
            Long tradeId,
            BigDecimal cashAfter
    ) {
    }
}
