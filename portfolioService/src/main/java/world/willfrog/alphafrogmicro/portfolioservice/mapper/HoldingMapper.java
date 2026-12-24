package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;

import java.util.List;

@Mapper
public interface HoldingMapper {

    /** 只删一个分仓的持仓；重算永远按分仓进行，不能把另一个分仓的持仓一起删掉。 */
    int deleteBySilo(@Param("portfolioId") Long portfolioId,
                     @Param("userId") String userId,
                     @Param("siloId") Long siloId);

    int insertBatch(@Param("list") List<PortfolioHoldingPo> list);

    /** siloId 为空时返回组合下两个分仓的全部持仓。 */
    List<PortfolioHoldingPo> listByPortfolio(@Param("portfolioId") Long portfolioId,
                                             @Param("userId") String userId,
                                             @Param("siloId") Long siloId);
}
