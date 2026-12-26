package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Component
public class ResultSnapshotFreezeSupport {
    private final PortfolioSiloMapper siloMapper;
    private final TradeMapper tradeMapper;
    private final CashFlowService cashFlowService;
    private final ResultSnapshotAssembler assembler;

    public ResultSnapshotFreezeSupport(PortfolioSiloMapper siloMapper,
                                       TradeMapper tradeMapper,
                                       CashFlowService cashFlowService,
                                       ResultSnapshotAssembler assembler) {
        this.siloMapper = siloMapper;
        this.tradeMapper = tradeMapper;
        this.cashFlowService = cashFlowService;
        this.assembler = assembler;
    }

    public ResultSnapshotAssembler.AssembledContent freeze(Long portfolioId,
                                                           String userId,
                                                           ValuationResponse valuation,
                                                           String silo) {
        LocalDate valuationDate = LocalDate.parse(valuation.getValuationDate());
        List<PortfolioSiloPo> silos = resolveManualSilo(portfolioId, silo);
        List<PortfolioTradePo> trades = new ArrayList<>();
        List<ResultSnapshotAssembler.SiloCash> cash = new ArrayList<>();
        for (PortfolioSiloPo siloPo : silos) {
            for (PortfolioTradePo trade : tradeMapper.listAll(portfolioId, userId, siloPo.getId())) {
                if (trade.getTradeDate() != null
                        && !LocalDate.parse(trade.getTradeDate()).isAfter(valuationDate)) {
                    trades.add(trade);
                }
            }
            for (ValuationMath.CashAmount amount : cashFlowService.cashAmounts(
                    portfolioId, userId, siloPo.getId(), valuationDate)) {
                cash.add(new ResultSnapshotAssembler.SiloCash(siloPo.getSilo(), amount.currency(), amount.amount()));
            }
        }
        return assembler.assemble(valuation, PortfolioConstants.SILO_MANUAL, trades, cash);
    }

    public void attachViewHashIfManual(Long portfolioId, String userId, String silo, ValuationResponse valuation) {
        String normalized = PortfolioSiloService.normalizeOptionalSilo(silo);
        if (!PortfolioConstants.SILO_MANUAL.equals(normalized) || valuation == null) {
            return;
        }
        ResultSnapshotAssembler.AssembledContent assembled = freeze(portfolioId, userId, valuation, normalized);
        valuation.setViewContentSha256(FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical()));
    }

    private List<PortfolioSiloPo> resolveManualSilo(Long portfolioId, String silo) {
        PortfolioSiloPo one = siloMapper.findByPortfolioAndSilo(portfolioId, silo);
        if (one == null) {
            throw ResultSnapshotException.notFound("组合不存在");
        }
        return List.of(one);
    }
}
