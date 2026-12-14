package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingUpsertRequest;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;

import java.util.List;

@Service
public class HoldingServiceImpl implements HoldingService {

    private final HoldingMapper holdingMapper;

    public HoldingServiceImpl(HoldingMapper holdingMapper) {
        this.holdingMapper = holdingMapper;
    }

    @Override
    public List<HoldingResponse> upsertHoldings(Long portfolioId, String userId, HoldingUpsertRequest request) {
        throw new BizException(ResponseCode.PARAM_ERROR, "持仓已改为按交易流水重算，不能再整表覆盖");
    }

    @Override
    public List<HoldingResponse> listHoldings(Long portfolioId, String userId) {
        return holdingMapper.listByPortfolio(portfolioId, userId).stream().map(this::toResponse).toList();
    }

    private HoldingResponse toResponse(PortfolioHoldingPo po) {
        return HoldingResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .symbol(po.getSymbol())
                .symbolType(po.getSymbolType())
                .currency(po.getCurrency())
                .exchange(po.getExchange())
                .positionSide(po.getPositionSide())
                .quantity(po.getQuantity())
                .avgCost(po.getAvgCost())
                .updatedAt(po.getUpdatedAt())
                .build();
    }
}
