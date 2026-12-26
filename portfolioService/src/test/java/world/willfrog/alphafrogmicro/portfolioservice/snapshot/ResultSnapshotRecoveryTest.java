package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResultSnapshotRecoveryTest {
    @Mock
    private ResultSnapshotMapper snapshotMapper;
    @Mock
    private ResultSnapshotWriter writer;
    @Mock
    private ValuationService valuationService;

    private ResultSnapshotAssembler assembler;
    private ResultSnapshotRecovery recovery;

    @BeforeEach
    void setUp() {
        assembler = new ResultSnapshotAssembler();
        recovery = new ResultSnapshotRecovery(snapshotMapper, writer, assembler, valuationService);
        lenient().when(valuationService.resolveDate("2026-12-26")).thenReturn(LocalDate.parse("2026-12-26"));
    }

    @Test
    void returnsExistingWhenReconstructedViewHashMatches() {
        ResultSnapshotAssembler.AssembledContent assembled = assembler.assemble(
                valuation(), "MANUAL", List.of(), List.of());
        String stored = assembler.withPortfolioVersion(assembled.contentCanonical(), 3);
        ResultSnapshotPo existing = new ResultSnapshotPo();
        existing.setId(7L);
        existing.setContentCanonical(stored);
        existing.setContentSha256(FrozenInputCanonicalizer.sha256Hex(stored));
        when(snapshotMapper.findByIdempotencyKey("user-1", 22L, "key-1")).thenReturn(existing);

        ResultSnapshotPo result = recovery.recover(new CreateResultSnapshotCommand(
                22L, "user-1", "2026-12-26", "MANUAL",
                FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical()), "key-1"));
        assertEquals(7L, result.getId());
    }

    @Test
    void conflictsWhenSameKeyHasDifferentViewHash() {
        ResultSnapshotAssembler.AssembledContent assembled = assembler.assemble(
                valuation(), "MANUAL", List.of(), List.of());
        String stored = assembler.withPortfolioVersion(assembled.contentCanonical(), 3);
        ResultSnapshotPo existing = new ResultSnapshotPo();
        existing.setId(7L);
        existing.setContentCanonical(stored);
        existing.setContentSha256(FrozenInputCanonicalizer.sha256Hex(stored));
        when(snapshotMapper.findByIdempotencyKey("user-1", 22L, "key-1")).thenReturn(existing);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class, () -> recovery.recover(
                new CreateResultSnapshotCommand(
                        22L, "user-1", "2026-12-26", "MANUAL", "a".repeat(64), "key-1")));
        assertEquals(ResultSnapshotCodes.ERROR_IDEMPOTENCY_KEY_CONFLICT, ex.getErrorCode());
    }

    @Test
    void returnsExistingWhenRequestDateHasTimeSuffix() {
        ResultSnapshotAssembler.AssembledContent assembled = assembler.assemble(
                valuation(), "MANUAL", List.of(), List.of());
        String stored = assembler.withPortfolioVersion(assembled.contentCanonical(), 3);
        ResultSnapshotPo existing = new ResultSnapshotPo();
        existing.setId(7L);
        existing.setContentCanonical(stored);
        existing.setContentSha256(FrozenInputCanonicalizer.sha256Hex(stored));
        when(snapshotMapper.findByIdempotencyKey("user-1", 22L, "key-1")).thenReturn(existing);
        when(valuationService.resolveDate("2026-12-26T10:00:00")).thenReturn(LocalDate.parse("2026-12-26"));

        ResultSnapshotPo result = recovery.recover(new CreateResultSnapshotCommand(
                22L, "user-1", "2026-12-26T10:00:00", "MANUAL",
                FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical()), "key-1"));
        assertEquals(7L, result.getId());
    }

    @Test
    void secondUniqueConflictReturnsExistingWhenKeyMatches() {
        ResultSnapshotAssembler.AssembledContent assembled = assembler.assemble(
                valuation(), "MANUAL", List.of(), List.of());
        String stored = assembler.withPortfolioVersion(assembled.contentCanonical(), 3);
        ResultSnapshotPo existing = new ResultSnapshotPo();
        existing.setId(9L);
        existing.setContentCanonical(stored);
        existing.setContentSha256(FrozenInputCanonicalizer.sha256Hex(stored));
        when(snapshotMapper.findByIdempotencyKey("user-1", 22L, "key-1"))
                .thenReturn(null)
                .thenReturn(existing);
        when(writer.create(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new DuplicateKeyException("idempotency"));

        ResultSnapshotPo result = recovery.recover(new CreateResultSnapshotCommand(
                22L, "user-1", "2026-12-26", "MANUAL",
                FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical()), "key-1"));
        assertEquals(9L, result.getId());
    }

    private static ValuationResponse valuation() {
        return ValuationResponse.builder()
                .valuationDate("2026-12-26")
                .multiCurrencyMixed(false)
                .currency("CNY")
                .totalValue(new BigDecimal("1.00"))
                .pnlAbs(new BigDecimal("0.00"))
                .pnlPct(new BigDecimal("0"))
                .cashBalance(new BigDecimal("1.00"))
                .netValue(new BigDecimal("1.00"))
                .silo("MANUAL")
                .currencyTotals(List.of())
                .positions(List.of())
                .build();
    }
}
