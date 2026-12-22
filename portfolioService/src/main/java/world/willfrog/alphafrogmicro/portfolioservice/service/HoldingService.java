package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingUpsertRequest;

import java.util.List;

public interface HoldingService {
    List<HoldingResponse> upsertHoldings(Long portfolioId, String userId, HoldingUpsertRequest request);

    /** 持仓查询，可按分仓过滤；组合不存在或不属于当前用户返回 404，本人已归档组合保持只读可查。 */
    List<HoldingResponse> listHoldings(Long portfolioId, String userId, String silo);
}
