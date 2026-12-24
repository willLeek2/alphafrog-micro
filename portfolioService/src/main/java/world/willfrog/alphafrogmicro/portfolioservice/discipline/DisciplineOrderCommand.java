package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.math.BigDecimal;
import java.util.List;

/**
 * 组合 02 一次规则检查要写入纪律分仓的指令集合。
 * checkBatchId 用来拒绝同一检查批次的重复写入；triggerEventId、ruleId、ruleVersion 写进每条流水的 payload 便于追溯。
 */
public record DisciplineOrderCommand(
        Long portfolioId,
        String userId,
        String silo,
        String checkBatchId,
        String triggerEventId,
        String ruleId,
        String ruleVersion,
        List<Order> orders
) {
    public record Order(
            String clientOrderRef,
            String symbol,
            String symbolType,
            String side,
            BigDecimal quantity,
            BigDecimal price,
            String tradeDate,
            String note
    ) {
    }
}
