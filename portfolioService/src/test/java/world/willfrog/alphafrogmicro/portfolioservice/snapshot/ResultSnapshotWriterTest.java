package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioInputVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotStatusLogPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioInputVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotStatusLogMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResultSnapshotWriterTest {
    private static final Long PORTFOLIO_ID = 22L;
    private static final Long SILO_ID = 8L;
    private static final String USER_ID = "user-1";
    private static final String VALUATION_DATE = "2026-12-26";
    private static final String KEY = "key-1";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-26T08:00:00Z"), SHANGHAI);

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private ValuationService valuationService;
    @Mock
    private ResultSnapshotMapper snapshotMapper;
    @Mock
    private ResultSnapshotStatusLogMapper statusLogMapper;
    @Mock
    private PortfolioInputVersionMapper inputVersionMapper;

    private ResultSnapshotWriter writer;
    private ResultSnapshotAssembler assembler;

    @BeforeEach
    void setUp() {
        assembler = new ResultSnapshotAssembler();
        ResultSnapshotFreezeSupport freezeSupport = new ResultSnapshotFreezeSupport(assembler);
        writer = new ResultSnapshotWriter(
                portfolioMapper, valuationService, snapshotMapper, statusLogMapper, inputVersionMapper,
                assembler, freezeSupport, CLOCK);
    }

    @Test
    void savesCurrentValuationAsAvailableSnapshot() {
        stubLockActive();
        stubManualFreeze(List.of(buyTrade()), List.of(new ValuationMath.CashAmount("CNY", new BigDecimal("1000.00"))));
        when(snapshotMapper.countByUserId(USER_ID)).thenReturn(0L);
        when(snapshotMapper.maxVersionSeq(anyString())).thenReturn(null);
        when(snapshotMapper.findLatestByChain(anyString())).thenReturn(null);
        when(snapshotMapper.findAvailableByChain(anyString())).thenReturn(null);
        when(inputVersionMapper.findByPortfolioAndHash(eq(PORTFOLIO_ID), anyString())).thenReturn(null);
        when(inputVersionMapper.maxVersionNo(PORTFOLIO_ID)).thenReturn(null);
        when(snapshotMapper.insert(any())).thenAnswer(invocation -> {
            ResultSnapshotPo po = invocation.getArgument(0);
            po.setId(501L);
            return 1;
        });

        ResultSnapshotPo saved = writer.create(command(expectedHash(List.of(buyTrade()), cash("1000.00"))));

        assertEquals(501L, saved.getId());
        assertEquals("AVAILABLE", saved.getStatus());
        assertEquals("R-user-1-2026-12-26-1", saved.getResultNo());
        assertEquals(1, saved.getVersionSeq());
        assertEquals(1, saved.getPortfolioVersion());
        assertEquals(ResultSnapshotCodes.versionChainId(PORTFOLIO_ID), saved.getVersionChainId());
        assertEquals(ResultSnapshotCodes.CATEGORY_MANUAL_TRADE_VALUATION, saved.getResultCategory());
        assertEquals(ResultSnapshotCodes.KIND_POINT_IN_TIME, saved.getResultKind());
        assertNotNull(saved.getCreatedAt());
        assertNotNull(saved.getContentCanonical());
        assertEquals(FrozenInputCanonicalizer.sha256Hex(saved.getContentCanonical()), saved.getContentSha256());
        assertTrue(saved.getContentCanonical().contains("\"valuationDate\":\"2026-12-26\""));
        assertTrue(saved.getContentCanonical().contains("\"netValue\":\"101000.00\""));
        assertTrue(saved.getContentCanonical().contains("\"cashBalance\":\"1000.00\""));
        assertTrue(saved.getContentCanonical().contains("\"silo\":\"MANUAL\""));
        assertFalse(saved.getContentCanonical().contains("navSeries"));
        verify(snapshotMapper).applyLockTimeout();
        verify(statusLogMapper).insert(any(ResultSnapshotStatusLogPo.class));
        ArgumentCaptor<PortfolioInputVersionPo> versionCaptor = ArgumentCaptor.forClass(PortfolioInputVersionPo.class);
        verify(inputVersionMapper).insert(versionCaptor.capture());
        assertEquals(1, versionCaptor.getValue().getVersionNo());
    }

    @Test
    void rejectsArchivedPortfolio() {
        when(portfolioMapper.lockActive(PORTFOLIO_ID, USER_ID)).thenReturn(null);
        PortfolioPo archived = new PortfolioPo();
        archived.setId(PORTFOLIO_ID);
        archived.setUserId(USER_ID);
        archived.setStatus("archived");
        when(portfolioMapper.findAnyByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(archived);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> writer.create(command("a".repeat(64))));
        assertEquals(ResultSnapshotCodes.ERROR_ARCHIVED_PORTFOLIO_READONLY, ex.getErrorCode());
        verify(snapshotMapper, never()).insert(any());
    }

    @Test
    void missingActiveRowIsNotFoundNotRetry() {
        when(portfolioMapper.lockActive(PORTFOLIO_ID, USER_ID)).thenReturn(null);
        when(portfolioMapper.findAnyByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(null);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> writer.create(command("a".repeat(64))));
        assertEquals("PORTFOLIO_NOT_FOUND", ex.getErrorCode());
        verify(snapshotMapper, never()).insert(any());
    }

    @Test
    void lockTimeoutReturnsPleaseRetry() {
        when(portfolioMapper.lockActive(PORTFOLIO_ID, USER_ID))
                .thenThrow(new CannotAcquireLockException("lock_timeout"));

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> writer.create(command("a".repeat(64))));
        assertEquals(ResultSnapshotCodes.ERROR_PLEASE_RETRY, ex.getErrorCode());
    }

    @Test
    void insertLockTimeoutReturnsPleaseRetry() {
        stubLockActive();
        stubManualFreeze(List.of(), List.of());
        when(snapshotMapper.countByUserId(USER_ID)).thenReturn(0L);
        when(snapshotMapper.maxVersionSeq(anyString())).thenReturn(null);
        when(snapshotMapper.findLatestByChain(anyString())).thenReturn(null);
        when(snapshotMapper.findAvailableByChain(anyString())).thenReturn(null);
        when(inputVersionMapper.findByPortfolioAndHash(eq(PORTFOLIO_ID), anyString())).thenReturn(null);
        when(inputVersionMapper.maxVersionNo(PORTFOLIO_ID)).thenReturn(null);
        when(snapshotMapper.insert(any())).thenThrow(new CannotAcquireLockException("lock_timeout"));

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> writer.create(command(expectedHash(List.of(), List.of()))));
        assertEquals(ResultSnapshotCodes.ERROR_PLEASE_RETRY, ex.getErrorCode());
    }

    @Test
    void uniqueConflictMessageContainingLockTimeoutIsNotLockTimeout() {
        DuplicateKeyException conflict = new DuplicateKeyException(
                "ERROR: duplicate key value violates unique constraint\n"
                        + "Detail: Key (user_id, portfolio_id, idempotency_key)=(user-1, 22, lock_timeout-e2e-1) already exists.");
        assertFalse(ResultSnapshotWriter.isLockTimeout(conflict));
    }

    @Test
    void hashMismatchReturnsContentChanged() {
        stubLockActive();
        stubManualFreeze(List.of(), List.of());

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> writer.create(command("b".repeat(64))));
        assertEquals(ResultSnapshotCodes.ERROR_CONTENT_CHANGED, ex.getErrorCode());
        verify(snapshotMapper, never()).insert(any());
    }

    @Test
    void demotesPreviousAvailableToSuperseded() {
        stubLockActive();
        stubManualFreeze(List.of(), List.of());
        ResultSnapshotPo previous = new ResultSnapshotPo();
        previous.setId(400L);
        previous.setPortfolioInputHash("old");
        previous.setAttemptNo(1);
        when(snapshotMapper.countByUserId(USER_ID)).thenReturn(1L);
        when(snapshotMapper.maxVersionSeq(anyString())).thenReturn(1);
        when(snapshotMapper.findLatestByChain(anyString())).thenReturn(previous);
        when(snapshotMapper.findAvailableByChain(anyString())).thenReturn(previous);
        when(inputVersionMapper.findByPortfolioAndHash(eq(PORTFOLIO_ID), anyString())).thenReturn(null);
        when(inputVersionMapper.maxVersionNo(PORTFOLIO_ID)).thenReturn(1);
        when(snapshotMapper.insert(any())).thenAnswer(invocation -> {
            ResultSnapshotPo po = invocation.getArgument(0);
            po.setId(501L);
            return 1;
        });

        ResultSnapshotPo saved = writer.create(command(expectedHash(List.of(), List.of())));

        assertEquals(501L, saved.getId());
        assertEquals(2, saved.getVersionSeq());
        verify(snapshotMapper).demoteAvailable(eq(400L), eq("SUPERSEDED"), any());
        verify(snapshotMapper).setSupersededBySnapshotId(400L, 501L);
    }

    private void stubLockActive() {
        when(portfolioMapper.lockActive(PORTFOLIO_ID, USER_ID)).thenReturn(PORTFOLIO_ID);
    }

    private void stubManualFreeze(List<PortfolioTradePo> trades, List<ValuationMath.CashAmount> cash) {
        when(valuationService.resolveDate(VALUATION_DATE)).thenReturn(LocalDate.parse(VALUATION_DATE));
        when(valuationService.valuateManual(PORTFOLIO_ID, USER_ID, VALUATION_DATE))
                .thenReturn(new ValuationService.ManualLedger(valuation(), trades, cash));
    }

    private CreateResultSnapshotCommand command(String expectedHash) {
        return new CreateResultSnapshotCommand(
                PORTFOLIO_ID, USER_ID, VALUATION_DATE, "MANUAL", expectedHash, KEY);
    }

    private String expectedHash(List<PortfolioTradePo> trades, List<ResultSnapshotAssembler.SiloCash> cash) {
        return FrozenInputCanonicalizer.sha256Hex(
                assembler.assemble(valuation(), "MANUAL", trades, cash).contentCanonical());
    }

    private static List<ResultSnapshotAssembler.SiloCash> cash(String amount) {
        return List.of(new ResultSnapshotAssembler.SiloCash("MANUAL", "CNY", new BigDecimal(amount)));
    }

    private static PortfolioTradePo buyTrade() {
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(31L);
        trade.setPortfolioId(PORTFOLIO_ID);
        trade.setUserId(USER_ID);
        trade.setSiloId(SILO_ID);
        trade.setSymbol("600036.SH");
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setEventType("BUY");
        trade.setQuantity(new BigDecimal("100"));
        trade.setPrice(new BigDecimal("10"));
        trade.setFee(BigDecimal.ZERO);
        trade.setSlippage(BigDecimal.ZERO);
        trade.setTradeDate("2026-12-20");
        return trade;
    }

    private static ValuationResponse valuation() {
        return ValuationResponse.builder()
                .valuationDate(VALUATION_DATE)
                .multiCurrencyMixed(false)
                .currency("CNY")
                .totalValue(new BigDecimal("100000.00"))
                .pnlAbs(new BigDecimal("500.00"))
                .pnlPct(new BigDecimal("0.0050"))
                .cashBalance(new BigDecimal("1000.00"))
                .netValue(new BigDecimal("101000.00"))
                .silo("MANUAL")
                .currencyTotals(List.of(ValuationResponse.CurrencyTotal.builder()
                        .currency("CNY")
                        .totalMarketValue(new BigDecimal("100000.00"))
                        .totalCost(new BigDecimal("99500.00"))
                        .unrealizedPnl(new BigDecimal("500.00"))
                        .unrealizedPnlPct(new BigDecimal("0.0050"))
                        .cashBalance(new BigDecimal("1000.00"))
                        .netValue(new BigDecimal("101000.00"))
                        .build()))
                .positions(List.of(ValuationResponse.ValuationPosition.builder()
                        .silo("MANUAL")
                        .symbol("600036.SH")
                        .symbolName("招商银行")
                        .symbolType("stock")
                        .currency("CNY")
                        .quantity(new BigDecimal("100"))
                        .avgCost(new BigDecimal("10"))
                        .lastPrice(new BigDecimal("10.05"))
                        .priceDate("2026-12-26")
                        .priceStatus("OFFICIAL")
                        .marketValue(new BigDecimal("1005.00"))
                        .unrealizedPnl(new BigDecimal("5.00"))
                        .unrealizedPnlPct(new BigDecimal("0.0050"))
                        .build()))
                .build();
    }
}
