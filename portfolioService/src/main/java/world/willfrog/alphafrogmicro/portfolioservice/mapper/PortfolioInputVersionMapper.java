package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioInputVersionPo;

@Mapper
public interface PortfolioInputVersionMapper {

    int insert(PortfolioInputVersionPo po);

    PortfolioInputVersionPo findByPortfolioAndHash(@Param("portfolioId") Long portfolioId,
                                                   @Param("inputHash") String inputHash);

    Integer maxVersionNo(@Param("portfolioId") Long portfolioId);
}
