package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;

import java.util.List;

@Mapper
public interface StrategyDefinitionMapper {

    int insert(StrategyDefinitionPo po);

    StrategyDefinitionPo findByIdAndUser(@Param("id") Long id, @Param("userId") String userId);

    List<StrategyDefinitionPo> list(@Param("userId") String userId,
                                    @Param("status") String status,
                                    @Param("keyword") String keyword,
                                    @Param("offset") int offset,
                                    @Param("limit") int limit);

    long count(@Param("userId") String userId,
               @Param("status") String status,
               @Param("keyword") String keyword);

    int update(StrategyDefinitionPo po);

    int archive(@Param("id") Long id, @Param("userId") String userId);

    /** 同一纪律分仓内全部未归档规则，按名次升序。 */
    List<StrategyDefinitionPo> listBySiloId(@Param("siloId") Long siloId);

    /** 同一纪律分仓内启用且未归档的规则，按名次升序；含尚未保存结构化版本的旧规则。 */
    List<StrategyDefinitionPo> listEnabledBySiloId(@Param("siloId") Long siloId);

    int updateRank(@Param("id") Long id, @Param("userId") String userId, @Param("rank") Integer rank);

    int updateCurrentVersion(@Param("id") Long id,
                             @Param("userId") String userId,
                             @Param("currentVersionId") Long currentVersionId);

    int updateDisciplineFields(StrategyDefinitionPo po);

    Integer maxRankBySiloId(@Param("siloId") Long siloId);

    int countBySiloIdAndRank(@Param("siloId") Long siloId,
                             @Param("rank") Integer rank,
                             @Param("excludeId") Long excludeId);
}
