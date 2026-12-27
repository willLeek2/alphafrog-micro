package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;

import java.util.List;

@Mapper
public interface StrategyTriggerEventMapper {

    int insert(StrategyTriggerEventPo po);

    /** 按检查时间倒序。 */
    List<StrategyTriggerEventPo> listByPortfolio(@Param("portfolioId") Long portfolioId,
                                                 @Param("userId") String userId,
                                                 @Param("offset") int offset,
                                                 @Param("limit") int limit);

    long countByPortfolio(@Param("portfolioId") Long portfolioId, @Param("userId") String userId);
}
