package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;

import java.util.List;

@Mapper
public interface PortfolioCashFlowMapper {

    int insert(PortfolioCashFlowPo po);

    /** 按业务日期、编号升序，供累计现金余额。excludeTradeId 不为空时排除那条交易对应的现金流水（修改、删除流水前的重算）。 */
    List<PortfolioCashFlowPo> listBySilo(@Param("portfolioId") Long portfolioId,
                                         @Param("userId") String userId,
                                         @Param("siloId") Long siloId,
                                         @Param("excludeTradeId") Long excludeTradeId);

    List<PortfolioCashFlowPo> listByPortfolio(@Param("portfolioId") Long portfolioId, @Param("userId") String userId);

    PortfolioCashFlowPo findByTradeId(@Param("portfolioId") Long portfolioId, @Param("tradeId") Long tradeId);

    int deleteByTradeId(@Param("portfolioId") Long portfolioId, @Param("tradeId") Long tradeId);
}
