package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

/**
 * 把数据库唯一约束冲突转成 409。提交时才暴露的冲突走同一条规则。
 */
public final class DisciplineConflicts {
    private DisciplineConflicts() {
    }

    public static BizException mapDuplicate(DuplicateKeyException ex) {
        String detail = "";
        if (ex != null && ex.getMostSpecificCause() != null && ex.getMostSpecificCause().getMessage() != null) {
            detail = ex.getMostSpecificCause().getMessage();
        } else if (ex != null && ex.getMessage() != null) {
            detail = ex.getMessage();
        }
        if (detail.contains("uq_strategy_definition_silo_rank")) {
            return new BizException(ResponseCode.DATA_EXIST, DisciplineRuleService.MESSAGE_RANK_DUPLICATE);
        }
        return new BizException(ResponseCode.DATA_EXIST, DisciplineRuleService.MESSAGE_CONFLICT);
    }
}
