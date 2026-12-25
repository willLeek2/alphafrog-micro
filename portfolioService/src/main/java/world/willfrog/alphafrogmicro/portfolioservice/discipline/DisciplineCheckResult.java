package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;

import java.util.List;

/**
 * 一次「检查一次」的结果：服务端生成的检查批次编号、每套启用规则的触发事件、检查后的纪律分仓快照。
 */
public record DisciplineCheckResult(
        String checkBatchId,
        List<StrategyTriggerEventPo> events,
        SiloSnapshot after
) {
}
