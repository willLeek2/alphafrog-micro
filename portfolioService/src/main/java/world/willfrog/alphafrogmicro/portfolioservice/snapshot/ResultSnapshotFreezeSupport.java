package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.util.ArrayList;
import java.util.List;

@Component
public class ResultSnapshotFreezeSupport {
    private final ResultSnapshotAssembler assembler;

    public ResultSnapshotFreezeSupport(ResultSnapshotAssembler assembler) {
        this.assembler = assembler;
    }

    public ResultSnapshotAssembler.AssembledContent freeze(ValuationService.ManualLedger ledger) {
        List<ResultSnapshotAssembler.SiloCash> cash = new ArrayList<>();
        List<ValuationMath.CashAmount> amounts = ledger.cash() == null ? List.of() : ledger.cash();
        for (ValuationMath.CashAmount amount : amounts) {
            cash.add(new ResultSnapshotAssembler.SiloCash(
                    PortfolioConstants.SILO_MANUAL, amount.currency(), amount.amount()));
        }
        return assembler.assemble(
                ledger.response(), PortfolioConstants.SILO_MANUAL, ledger.trades(), cash);
    }

    public void attachViewHash(ValuationService.ManualLedger ledger) {
        if (ledger == null || ledger.response() == null) {
            return;
        }
        ResultSnapshotAssembler.AssembledContent assembled = freeze(ledger);
        ledger.response().setViewContentSha256(FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical()));
    }
}
