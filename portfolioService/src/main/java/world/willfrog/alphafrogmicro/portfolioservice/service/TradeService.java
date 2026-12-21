package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;

import java.util.List;

public interface TradeService {

    List<TradeResponse> createTrades(Long portfolioId, String userId, TradeCreateRequest request);

    TradeResponse getTrade(Long portfolioId, String userId, Long tradeId);

    TradeResponse updateTrade(Long portfolioId, String userId, Long tradeId, world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem item);

    void deleteTrade(Long portfolioId, String userId, Long tradeId);

    PageResult<TradeResponse> listTrades(Long portfolioId,
                                         String userId,
                                         String fromDate,
                                         String toDate,
                                         String eventType,
                                         String symbol,
                                         int page,
                                         int size);
}
