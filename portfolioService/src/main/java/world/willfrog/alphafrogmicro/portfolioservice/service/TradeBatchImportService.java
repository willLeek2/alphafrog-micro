package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateResponse;

/**
 * 手动分仓一次补录多笔历史操作。整批校验：窗口、每笔要素、交易单位、按时间顺序模拟现金与持仓；
 * 有一笔不通过就整批不入账，并把每一笔的问题都报出来。
 */
public interface TradeBatchImportService {
    TradeBatchCreateResponse importBatch(Long portfolioId, String userId, TradeBatchCreateRequest request);
}
