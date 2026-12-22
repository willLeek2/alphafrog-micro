package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;

import java.util.List;

/**
 * 手工买卖。读写和重放都按分仓限定：新增只进手动分仓，修改不能跨分仓，删除按原流水所在分仓重算。
 */
public interface TradeService {
    List<TradeResponse> createTrades(Long portfolioId, String userId, TradeCreateRequest request);

    TradeResponse getTrade(Long portfolioId, String userId, Long tradeId);

    TradeResponse updateTrade(Long portfolioId, String userId, Long tradeId, TradeCreateItem item);

    void deleteTrade(Long portfolioId, String userId, Long tradeId);

    PageResult<TradeResponse> listTrades(Long portfolioId,
                                         String userId,
                                         String fromDate,
                                         String toDate,
                                         String eventType,
                                         String symbol,
                                         String silo,
                                         int page,
                                         int size);
}
