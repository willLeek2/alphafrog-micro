package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotResponse;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResultSnapshotServiceTest {
    private static final String CANONICAL =
            "{\"cashBalance\":\"1.00\",\"meta\":{\"dataCutoffAt\":\"2026-12-26\",\"portfolioInputHash\":\"ab\",\"portfolioVersion\":1}}";

    @Mock
    private ResultSnapshotFacade facade;
    @Mock
    private ResultSnapshotMapper snapshotMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private ValuationService valuationService;

    @Test
    void getParsesContentAfterHashMatches() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        ResultSnapshotPo po = sample(CANONICAL, FrozenInputCanonicalizer.sha256Hex(CANONICAL));
        when(snapshotMapper.findByIdAndPortfolioAndUser(8L, 22L, "user-1")).thenReturn(po);

        ResultSnapshotResponse response = service.get(22L, "user-1", 8L);

        assertEquals(8L, response.getId());
        assertEquals("2026-12-26", response.getDataCutoffAt());
        assertEquals(CANONICAL, response.getContentCanonical());
        assertTrue(response.getIntegrityOk());
        assertEquals("1.00", ((Map<?, ?>) response.getContent()).get("cashBalance"));
    }

    @Test
    void getRejectsWhenHashDoesNotMatch() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        ResultSnapshotPo po = sample(CANONICAL, "0".repeat(64));
        when(snapshotMapper.findByIdAndPortfolioAndUser(8L, 22L, "user-1")).thenReturn(po);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> service.get(22L, "user-1", 8L));
        assertEquals(ResultSnapshotCodes.ERROR_CONTENT_HASH_MISMATCH, ex.getErrorCode());
    }

    @Test
    void listOmitsCanonicalAndKeepsRowWhenHashFails() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        ResultSnapshotPo po = sample(CANONICAL, "0".repeat(64));
        when(portfolioMapper.findAnyByIdAndUser(22L, "user-1")).thenReturn(new PortfolioPo());
        when(snapshotMapper.listByPortfolio(22L, "user-1", 0, 20)).thenReturn(List.of(po));
        when(snapshotMapper.countByPortfolio(22L, "user-1")).thenReturn(1L);

        PageResult<ResultSnapshotResponse> page = service.list(22L, "user-1", 1, 20);

        assertEquals(1, page.getItems().size());
        assertNull(page.getItems().get(0).getContentCanonical());
        assertNull(page.getItems().get(0).getContent());
        assertEquals(false, page.getItems().get(0).getIntegrityOk());
    }

    @Test
    void getMissingRowIsNotFound() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        when(snapshotMapper.findByIdAndPortfolioAndUser(8L, 22L, "user-1")).thenReturn(null);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> service.get(22L, "user-1", 8L));
        assertEquals(ResultSnapshotCodes.ERROR_SNAPSHOT_NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void listMissingPortfolioIsNotFound() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        when(portfolioMapper.findAnyByIdAndUser(22L, "user-1")).thenReturn(null);

        ResultSnapshotException ex = assertThrows(ResultSnapshotException.class,
                () -> service.list(22L, "user-1", 1, 20));
        assertEquals("PORTFOLIO_NOT_FOUND", ex.getErrorCode());
    }

    @Test
    void listZeroSizeUsesDefaultPageSize() {
        ResultSnapshotService service = new ResultSnapshotService(facade, snapshotMapper, portfolioMapper, valuationService);
        when(portfolioMapper.findAnyByIdAndUser(22L, "user-1")).thenReturn(new PortfolioPo());
        when(snapshotMapper.countByPortfolio(22L, "user-1")).thenReturn(0L);
        when(snapshotMapper.listByPortfolio(22L, "user-1", 0, 20)).thenReturn(List.of());

        PageResult<ResultSnapshotResponse> page = service.list(22L, "user-1", 1, 0);

        assertEquals(20, page.getSize());
        assertEquals(1, page.getPage());
    }

    private static ResultSnapshotPo sample(String canonical, String sha) {
        ResultSnapshotPo po = new ResultSnapshotPo();
        po.setId(8L);
        po.setPortfolioId(22L);
        po.setResultNo("R-user-1-2026-12-26-1");
        po.setStatus("AVAILABLE");
        po.setVersionSeq(1);
        po.setPortfolioVersion(1);
        po.setContentCanonical(canonical);
        po.setContentSha256(sha);
        po.setCreatedAt(OffsetDateTime.parse("2026-12-26T12:00:00+08:00"));
        return po;
    }
}
