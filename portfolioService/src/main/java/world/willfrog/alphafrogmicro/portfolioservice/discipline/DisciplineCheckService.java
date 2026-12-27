package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;

/**
 * 纪律分仓「检查一次」：确认组合属于当前用户，按名次判断启用规则，写入买卖和触发事件。
 */
public interface DisciplineCheckService {
    DisciplineCheckResult checkOnce(Long portfolioId, String userId);

    PageResult<StrategyTriggerEventPo> listTriggerEvents(Long portfolioId, String userId, int page, int size);
}
