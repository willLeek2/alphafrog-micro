package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;

import java.util.List;

@Mapper
public interface TradeMapper {

    int insert(PortfolioTradePo trade);

    int update(PortfolioTradePo trade);

    int deleteById(@Param("portfolioId") Long portfolioId,
                   @Param("userId") String userId,
                   @Param("id") Long id);

    PortfolioTradePo findById(@Param("portfolioId") Long portfolioId,
                              @Param("userId") String userId,
                              @Param("id") Long id);

    List<PortfolioTradePo> listAll(@Param("portfolioId") Long portfolioId, @Param("userId") String userId);

    List<PortfolioTradePo> list(
            @Param("portfolioId") Long portfolioId,
            @Param("userId") String userId,
            @Param("fromDate") String fromDate,
            @Param("toDate") String toDate,
            @Param("eventType") String eventType,
            @Param("symbol") String symbol,
            @Param("offset") int offset,
            @Param("limit") int limit
    );

    long count(
            @Param("portfolioId") Long portfolioId,
            @Param("userId") String userId,
            @Param("fromDate") String fromDate,
            @Param("toDate") String toDate,
            @Param("eventType") String eventType,
            @Param("symbol") String symbol
    );
}
