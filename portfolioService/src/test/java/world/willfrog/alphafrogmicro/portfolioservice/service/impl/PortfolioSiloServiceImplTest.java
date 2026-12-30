package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioSiloServiceImplTest {

    @Mock
    private PortfolioSiloMapper siloMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private ValuationService valuationService;

    private PortfolioSiloServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PortfolioSiloServiceImpl(siloMapper, portfolioMapper, valuationService);
        Mockito.lenient().when(siloMapper.listByPortfolio(any(), any()))
                .thenReturn(List.of(silo(10L, "MANUAL"), silo(11L, "DISCIPLINE")));
    }

    @Test
    void createSilosWritesManualFirstThenDiscipline() {
        List<PortfolioSiloPo> created = service.createSilos(1L, "u");

        ArgumentCaptor<PortfolioSiloPo> rows = ArgumentCaptor.forClass(PortfolioSiloPo.class);
        verify(siloMapper, Mockito.times(2)).insert(rows.capture());
        assertEquals(List.of("MANUAL", "DISCIPLINE"),
                rows.getAllValues().stream().map(PortfolioSiloPo::getSilo).toList());
        assertEquals(List.of("MANUAL", "DISCIPLINE"), created.stream().map(PortfolioSiloPo::getSilo).toList());
        assertEquals(1L, created.get(0).getPortfolioId());
        assertEquals("u", created.get(1).getUserId());
        assertEquals("{}", created.get(0).getPayloadJson());
    }

    @Test
    void manualInputDefaultsToManualSiloAndRejectsDiscipline() {
        PortfolioPo portfolio = portfolio();
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio);
        when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));

        assertEquals(10L, service.requireManualSiloForInput(1L, "u", null).getId());
        assertEquals(10L, service.requireManualSiloForInput(1L, "u", " MANUAL ").getId());

        BizException error = assertThrows(BizException.class,
                () -> service.requireManualSiloForInput(1L, "u", "DISCIPLINE"));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_DISCIPLINE_MANUAL_INPUT, error.getMessage());
    }

    @Test
    void unknownSiloValueIsRejectedBeforeAnyLookup() {
        BizException error = assertThrows(BizException.class, () -> service.requireManualSiloForInput(1L, "u", "OTHER"));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_SILO_VALUE, error.getMessage());
        verify(portfolioMapper, never()).findByIdAndUser(any(), any());
        verify(siloMapper, never()).findByPortfolioAndSilo(any(), anyString());
        assertNull(PortfolioSiloService.normalizeOptionalSilo("  "));
    }

    @Test
    void missingPortfolioIsNotFoundAndDoesNotInsertSilos() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(null);
        BizException error = assertThrows(BizException.class, () -> service.requireSiloForUser(1L, "u", "MANUAL"));
        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND, error.getMessage());
        verify(siloMapper, never()).listByPortfolio(any(), any());
        verify(siloMapper, never()).insertIgnore(any());
    }

    @Test
    void missingDefaultSiloRowsAreInsertedThenRequeried() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));

        PortfolioSiloPo found = service.requireSiloForUser(1L, "u", "DISCIPLINE");

        assertEquals(11L, found.getId());
        ArgumentCaptor<PortfolioSiloPo> inserted = ArgumentCaptor.forClass(PortfolioSiloPo.class);
        verify(siloMapper, Mockito.times(2)).insertIgnore(inserted.capture());
        assertEquals(List.of("MANUAL", "DISCIPLINE"),
                inserted.getAllValues().stream().map(PortfolioSiloPo::getSilo).toList());
        assertEquals("{}", inserted.getAllValues().get(0).getPayloadJson());
        assertEquals("{}", inserted.getAllValues().get(1).getPayloadJson());
        assertEquals(1L, inserted.getAllValues().get(0).getPortfolioId());
        assertEquals("u", inserted.getAllValues().get(1).getUserId());
        verify(siloMapper).findByPortfolioAndSilo(1L, "DISCIPLINE");
    }

    @Test
    void missingOnlyDisciplineSiloInsertsThatRow() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of(silo(10L, "MANUAL")));
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));

        assertEquals(11L, service.requireSiloForUser(1L, "u", "DISCIPLINE").getId());

        ArgumentCaptor<PortfolioSiloPo> inserted = ArgumentCaptor.forClass(PortfolioSiloPo.class);
        verify(siloMapper).insertIgnore(inserted.capture());
        assertEquals("DISCIPLINE", inserted.getValue().getSilo());
        assertEquals("{}", inserted.getValue().getPayloadJson());
    }

    @Test
    void listSilosRequeriesAfterInsertingMissingDefaultRows() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        List<PortfolioSiloPo> both = List.of(silo(10L, "MANUAL"), silo(11L, "DISCIPLINE"));
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of(), both);

        List<PortfolioSiloPo> listed = service.listSilos(1L, "u");

        assertEquals(both, listed);
        verify(siloMapper, Mockito.times(2)).insertIgnore(any());
        verify(siloMapper, Mockito.times(2)).listByPortfolio(1L, "u");
    }

    @Test
    void optionalSiloIdReturnsNullWhenAbsentAndTheKeyWhenGiven() {
        assertNull(service.optionalSiloId(1L, "u", null));

        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));
        assertEquals(11L, service.optionalSiloId(1L, "u", "DISCIPLINE"));
    }

    @Test
    void snapshotsValuateEverySiloOnTheGivenDate() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        LocalDate date = LocalDate.parse("2024-01-05");
        when(valuationService.resolveDate("2024-01-05")).thenReturn(date);
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of(silo(10L, "MANUAL"), silo(11L, "DISCIPLINE")));
        SiloSnapshot manual = snapshot("MANUAL");
        SiloSnapshot discipline = snapshot("DISCIPLINE");
        when(valuationService.snapshotOf(any(), any(), any(), any())).thenReturn(manual, discipline);

        List<SiloSnapshot> result = service.snapshots(1L, "u", "2024-01-05");

        assertEquals(List.of("MANUAL", "DISCIPLINE"), result.stream().map(SiloSnapshot::getSilo).toList());
        verify(valuationService).snapshotOf(portfolio(), "u", silo(10L, "MANUAL"), date);
        verify(valuationService).snapshotOf(portfolio(), "u", silo(11L, "DISCIPLINE"), date);
    }

    @Test
    void updatePayloadMergesJsonObjectOnDisciplineSilo() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));
        when(siloMapper.updatePayload(11L, 1L, "u", "{\"latestRunId\":\"r1\"}")).thenReturn(1);

        service.updatePayload(1L, "u", "DISCIPLINE", "{\"latestRunId\":\"r1\"}");

        verify(siloMapper).updatePayload(11L, 1L, "u", "{\"latestRunId\":\"r1\"}");
    }

    @Test
    void updatePayloadBlankJsonStoresEmptyObject() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));
        when(siloMapper.updatePayload(11L, 1L, "u", "{}")).thenReturn(1);

        service.updatePayload(1L, "u", "DISCIPLINE", "  ");

        verify(siloMapper).updatePayload(11L, 1L, "u", "{}");
    }

    @Test
    void updatePayloadRejectsNonDisciplineSilo() {
        BizException manual = assertThrows(BizException.class,
                () -> service.updatePayload(1L, "u", "MANUAL", "{\"latestRunId\":\"r1\"}"));
        assertEquals(ResponseCode.PARAM_ERROR, manual.getCode());
        assertEquals(PortfolioConstants.MESSAGE_DISCIPLINE_PAYLOAD_ONLY, manual.getMessage());
        verify(siloMapper, never()).updatePayload(any(), any(), any(), any());
    }

    @Test
    void updatePayloadRejectsArrayScalarAndBrokenJson() {
        assertEquals(PortfolioConstants.MESSAGE_PAYLOAD_JSON_OBJECT,
                assertThrows(BizException.class, () -> service.updatePayload(1L, "u", "DISCIPLINE", "[1]")).getMessage());
        assertEquals(PortfolioConstants.MESSAGE_PAYLOAD_JSON_OBJECT,
                assertThrows(BizException.class, () -> service.updatePayload(1L, "u", "DISCIPLINE", "\"x\"")).getMessage());
        assertEquals(PortfolioConstants.MESSAGE_PAYLOAD_JSON_OBJECT,
                assertThrows(BizException.class, () -> service.updatePayload(1L, "u", "DISCIPLINE", "{")).getMessage());
        verify(siloMapper, never()).updatePayload(any(), any(), any(), any());
    }

    @Test
    void updatePayloadZeroRowsIsNotFound() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));
        when(siloMapper.updatePayload(11L, 1L, "u", "{\"a\":1}")).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.updatePayload(1L, "u", "DISCIPLINE", "{\"a\":1}"));
        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND, error.getMessage());
    }

    @Test
    void getSiloIsTheInProcessEntryForPortfolio02UsingTodaysSnapshot() {
        PortfolioPo portfolio = portfolio();
        when(portfolioMapper.findByIdAndUser(1L, "7")).thenReturn(portfolio);
        PortfolioSiloPo discipline = silo(11L, "DISCIPLINE");
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(discipline);
        LocalDate today = LocalDate.parse("2024-01-05");
        when(valuationService.resolveDate(null)).thenReturn(today);
        SiloSnapshot snapshot = snapshot("DISCIPLINE");
        when(valuationService.snapshotOf(portfolio, "7", discipline, today)).thenReturn(snapshot);

        assertSame(snapshot, service.getSilo(1L, "7", "DISCIPLINE"));
        assertSame(discipline, service.requireSilo(1L, "DISCIPLINE"));
        assertEquals(ResponseCode.PARAM_ERROR,
                assertThrows(BizException.class, () -> service.requireSilo(1L, "OTHER")).getCode());
    }

    private static PortfolioPo portfolio() {
        PortfolioPo po = new PortfolioPo();
        po.setId(1L);
        po.setUserId("u");
        po.setBaseCurrency("CNY");
        po.setStatus("active");
        return po;
    }

    private static PortfolioSiloPo silo(long id, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setId(id);
        po.setPortfolioId(1L);
        po.setUserId("u");
        po.setSilo(silo);
        return po;
    }

    private static SiloSnapshot snapshot(String silo) {
        return SiloSnapshot.builder().portfolioId(1L).silo(silo).build();
    }
}
