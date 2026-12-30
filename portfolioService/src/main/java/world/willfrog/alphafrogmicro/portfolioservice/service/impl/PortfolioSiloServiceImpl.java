package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
public class PortfolioSiloServiceImpl implements PortfolioSiloService {

    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    private final PortfolioSiloMapper siloMapper;
    private final PortfolioMapper portfolioMapper;
    private final ValuationService valuationService;

    public PortfolioSiloServiceImpl(PortfolioSiloMapper siloMapper,
                                    PortfolioMapper portfolioMapper,
                                    ValuationService valuationService) {
        this.siloMapper = siloMapper;
        this.portfolioMapper = portfolioMapper;
        this.valuationService = valuationService;
    }

    @Override
    @Transactional
    public List<PortfolioSiloPo> createSilos(Long portfolioId, String userId) {
        List<PortfolioSiloPo> created = new ArrayList<>();
        OffsetDateTime now = OffsetDateTime.now();
        for (String silo : PortfolioConstants.SILO_ORDER) {
            PortfolioSiloPo po = new PortfolioSiloPo();
            po.setPortfolioId(portfolioId);
            po.setUserId(userId);
            po.setSilo(silo);
            po.setPayloadJson("{}");
            siloMapper.insert(po);
            po.setCreatedAt(now);
            po.setUpdatedAt(now);
            created.add(po);
        }
        return created;
    }

    @Override
    public PortfolioSiloPo requireSiloForUser(Long portfolioId, String userId, String silo) {
        String value = StringUtils.trimToNull(silo);
        if (value == null || !PortfolioConstants.SILO_ORDER.contains(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_SILO_VALUE);
        }
        requireActivePortfolio(portfolioId, userId);
        return requireSilo(portfolioId, value);
    }

    @Override
    public PortfolioSiloPo requireManualSiloForInput(Long portfolioId, String userId, String silo) {
        String value = PortfolioSiloService.normalizeOptionalSilo(silo);
        if (PortfolioConstants.SILO_DISCIPLINE.equals(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DISCIPLINE_MANUAL_INPUT);
        }
        return requireSiloForUser(portfolioId, userId, value == null ? PortfolioConstants.SILO_MANUAL : value);
    }

    @Override
    public Long optionalSiloId(Long portfolioId, String userId, String silo) {
        String value = PortfolioSiloService.normalizeOptionalSilo(silo);
        if (value == null) {
            return null;
        }
        return requireSiloForUser(portfolioId, userId, value).getId();
    }

    @Override
    public List<PortfolioSiloPo> listSilos(Long portfolioId, String userId) {
        requireActivePortfolio(portfolioId, userId);
        return siloMapper.listByPortfolio(portfolioId, userId);
    }

    @Override
    public List<SiloSnapshot> snapshots(Long portfolioId, String userId, String dateText) {
        PortfolioPo portfolio = requireActivePortfolio(portfolioId, userId);
        LocalDate date = valuationService.resolveDate(dateText);
        List<PortfolioSiloPo> silos = siloMapper.listByPortfolio(portfolioId, userId);
        if (silos.isEmpty()) {
            throw new BizException(ResponseCode.SYSTEM_ERROR, "组合缺少分仓记录");
        }
        List<SiloSnapshot> result = new ArrayList<>();
        for (PortfolioSiloPo silo : silos) {
            result.add(valuationService.snapshotOf(portfolio, userId, silo, date));
        }
        return result;
    }

    @Override
    public SiloSnapshot snapshot(Long portfolioId, String userId, String silo, String dateText) {
        PortfolioPo portfolio = requireActivePortfolio(portfolioId, userId);
        PortfolioSiloPo siloPo = requireSiloForUser(portfolioId, userId, silo);
        return valuationService.snapshotOf(portfolio, userId, siloPo, valuationService.resolveDate(dateText));
    }

    @Override
    public SiloSnapshot getSilo(Long portfolioId, String userId, String silo) {
        PortfolioPo portfolio = requireActivePortfolio(portfolioId, userId);
        PortfolioSiloPo siloPo = requireSilo(portfolioId, silo);
        return valuationService.snapshotOf(portfolio, userId, siloPo, valuationService.resolveDate(null));
    }

    @Override
    public void updatePayload(Long portfolioId, String userId, String silo, String payloadJson) {
        if (!PortfolioConstants.SILO_DISCIPLINE.equals(StringUtils.trimToNull(silo))) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DISCIPLINE_PAYLOAD_ONLY);
        }
        String json = requireJsonObject(payloadJson);
        PortfolioSiloPo po = requireSiloForUser(portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
        int updated = siloMapper.updatePayload(po.getId(), portfolioId, userId, json);
        if (updated != 1) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
    }

    @Override
    public PortfolioSiloPo requireSilo(long portfolioId, String silo) {
        if (silo == null || !PortfolioConstants.SILO_ORDER.contains(silo)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_SILO_VALUE);
        }
        PortfolioSiloPo po = siloMapper.findByPortfolioAndSilo(portfolioId, silo);
        if (po == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        return po;
    }

    private PortfolioPo requireActivePortfolio(Long portfolioId, String userId) {
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        ensureDefaultSilos(portfolioId, userId);
        return portfolio;
    }

    /**
     * 组合已确认存在且属于当前用户之后，缺 MANUAL 或 DISCIPLINE 分仓行时补上。
     * 用 uq_portfolio_silo (portfolio_id, silo) 做 ON CONFLICT DO NOTHING，随后由调用方再查一次。
     */
    private void ensureDefaultSilos(Long portfolioId, String userId) {
        List<PortfolioSiloPo> existing = siloMapper.listByPortfolio(portfolioId, userId);
        boolean hasManual = false;
        boolean hasDiscipline = false;
        if (existing != null) {
            for (PortfolioSiloPo row : existing) {
                if (PortfolioConstants.SILO_MANUAL.equals(row.getSilo())) {
                    hasManual = true;
                } else if (PortfolioConstants.SILO_DISCIPLINE.equals(row.getSilo())) {
                    hasDiscipline = true;
                }
            }
        }
        if (hasManual && hasDiscipline) {
            return;
        }
        if (!hasManual) {
            insertDefaultSilo(portfolioId, userId, PortfolioConstants.SILO_MANUAL);
        }
        if (!hasDiscipline) {
            insertDefaultSilo(portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
        }
    }

    private void insertDefaultSilo(Long portfolioId, String userId, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setPortfolioId(portfolioId);
        po.setUserId(userId);
        po.setSilo(silo);
        po.setPayloadJson("{}");
        siloMapper.insertIgnore(po);
    }

    private static String requireJsonObject(String payloadJson) {
        String json = StringUtils.isBlank(payloadJson) ? "{}" : payloadJson.trim();
        JsonNode node;
        try {
            node = PAYLOAD_MAPPER.readTree(json);
        } catch (Exception ignored) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_PAYLOAD_JSON_OBJECT);
        }
        if (node == null || !node.isObject()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_PAYLOAD_JSON_OBJECT);
        }
        return json;
    }
}
