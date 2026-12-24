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

    /** 某个分仓的全部流水，按交易日、编号升序，供持仓重放。重放永远按分仓进行，不接受空分仓。 */
    List<PortfolioTradePo> listAll(@Param("portfolioId") Long portfolioId,
                                   @Param("userId") String userId,
                                   @Param("siloId") Long siloId);

    List<PortfolioTradePo> list(
            @Param("portfolioId") Long portfolioId,
            @Param("userId") String userId,
            @Param("siloId") Long siloId,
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
            @Param("siloId") Long siloId,
            @Param("fromDate") String fromDate,
            @Param("toDate") String toDate,
            @Param("eventType") String eventType,
            @Param("symbol") String symbol
    );

    /** 同一分仓里 payload 的某个顶层字段等于给定值的流水数，用于拒绝重复的规则检查批次。 */
    long countByPayloadField(@Param("portfolioId") Long portfolioId,
                             @Param("siloId") Long siloId,
                             @Param("field") String field,
                             @Param("value") String value);
}
