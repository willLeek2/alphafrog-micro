package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyRuleVersionPo;

import java.util.List;

@Mapper
public interface StrategyRuleVersionMapper {

    int insert(StrategyRuleVersionPo po);

    StrategyRuleVersionPo findByStrategyAndVersion(@Param("strategyId") Long strategyId,
                                                   @Param("versionNo") Integer versionNo,
                                                   @Param("userId") String userId);

    /** 按版本号倒序。 */
    List<StrategyRuleVersionPo> listByStrategy(@Param("strategyId") Long strategyId,
                                               @Param("userId") String userId);

    Integer maxVersionNo(@Param("strategyId") Long strategyId);

    StrategyRuleVersionPo findById(@Param("id") Long id);
}
