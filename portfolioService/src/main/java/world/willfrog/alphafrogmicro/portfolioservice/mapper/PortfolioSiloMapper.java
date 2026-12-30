package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;

import java.util.List;

@Mapper
public interface PortfolioSiloMapper {

    int insert(PortfolioSiloPo po);

    /** 按主键升序返回，手动分仓先于纪律分仓建出来，所以排在前面。 */
    List<PortfolioSiloPo> listByPortfolio(@Param("portfolioId") Long portfolioId, @Param("userId") String userId);

    PortfolioSiloPo findByPortfolioAndSilo(@Param("portfolioId") Long portfolioId,
                                           @Param("silo") String silo);

    PortfolioSiloPo findById(@Param("portfolioId") Long portfolioId, @Param("id") Long id);

    int updatePayload(@Param("id") Long id, @Param("payloadJson") String payloadJson);
}
