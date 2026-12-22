package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingUpsertRequest;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.util.PortfolioConverter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class HoldingServiceImpl implements HoldingService {

    private final HoldingMapper holdingMapper;
    private final PortfolioMapper portfolioMapper;
    private final PortfolioSiloMapper siloMapper;

    public HoldingServiceImpl(HoldingMapper holdingMapper,
                              PortfolioMapper portfolioMapper,
                              PortfolioSiloMapper siloMapper) {
        this.holdingMapper = holdingMapper;
        this.portfolioMapper = portfolioMapper;
        this.siloMapper = siloMapper;
    }

    @Override
    public List<HoldingResponse> upsertHoldings(Long portfolioId, String userId, HoldingUpsertRequest request) {
        throw new BizException(ResponseCode.PARAM_ERROR, "持仓已改为按交易流水重算，不能再整表覆盖");
    }

    @Override
    public List<HoldingResponse> listHoldings(Long portfolioId, String userId, String silo) {
        // 已归档的组合也能查持仓，所以这里用不排除归档的查询。
        if (portfolioMapper.findAnyByIdAndUser(portfolioId, userId) == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        String siloValue = PortfolioSiloService.normalizeOptionalSilo(silo);
        Long siloId = null;
        if (siloValue != null) {
            PortfolioSiloPo siloPo = siloMapper.findByPortfolioAndSilo(portfolioId, siloValue);
            if (siloPo == null) {
                throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
            }
            siloId = siloPo.getId();
        }
        Map<Long, String> siloNames = new HashMap<>();
        for (PortfolioSiloPo po : siloMapper.listByPortfolio(portfolioId, userId)) {
            siloNames.put(po.getId(), po.getSilo());
        }
        return holdingMapper.listByPortfolio(portfolioId, userId, siloId).stream()
                .map(po -> PortfolioConverter.toHoldingResponse(po, siloNames.get(po.getSiloId())))
                .toList();
    }
}
