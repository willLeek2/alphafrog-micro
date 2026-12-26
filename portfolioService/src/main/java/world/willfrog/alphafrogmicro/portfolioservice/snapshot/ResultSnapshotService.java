package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;

import java.util.ArrayList;
import java.util.List;

@Component
public class ResultSnapshotService {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ResultSnapshotFacade facade;
    private final ResultSnapshotMapper snapshotMapper;

    public ResultSnapshotService(ResultSnapshotFacade facade, ResultSnapshotMapper snapshotMapper) {
        this.facade = facade;
        this.snapshotMapper = snapshotMapper;
    }

    public ResultSnapshotResponse create(CreateResultSnapshotCommand command) {
        validateCreate(command);
        return toResponse(facade.create(command), true);
    }

    private static void validateCreate(CreateResultSnapshotCommand command) {
        String key = command.idempotencyKey();
        if (key == null || key.isBlank() || key.length() > 128) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }
        if (!PortfolioConstants.SILO_MANUAL.equals(command.silo())) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }
        if (command.valuationDate() == null || command.valuationDate().isBlank()) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }
        String expected = command.expectedContentSha256();
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }
    }

    public PageResult<ResultSnapshotResponse> list(Long portfolioId, String userId, int page, int size) {
        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;
        List<ResultSnapshotPo> rows = snapshotMapper.listByPortfolio(portfolioId, userId, offset, pageSize);
        long total = snapshotMapper.countByPortfolio(portfolioId, userId);
        List<ResultSnapshotResponse> items = new ArrayList<>();
        for (ResultSnapshotPo row : rows) {
            items.add(toResponse(row, false));
        }
        return PageResult.<ResultSnapshotResponse>builder()
                .items(items)
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    public ResultSnapshotResponse get(Long portfolioId, String userId, Long snapshotId) {
        ResultSnapshotPo po = snapshotMapper.findByIdAndPortfolioAndUser(snapshotId, portfolioId, userId);
        if (po == null) {
            throw ResultSnapshotException.snapshotNotFound();
        }
        return toResponse(po, true);
    }

    private ResultSnapshotResponse toResponse(ResultSnapshotPo po, boolean includeContent) {
        String canonical = po.getContentCanonical() == null ? "" : po.getContentCanonical();
        String expected = po.getContentSha256() == null ? "" : po.getContentSha256();
        String actual = FrozenInputCanonicalizer.sha256Hex(canonical);
        boolean ok = actual.equals(expected);
        if (includeContent && !ok) {
            throw ResultSnapshotException.hashMismatch();
        }

        String dataCutoffAt = null;
        String silo = null;
        Object content = null;
        if (ok) {
            try {
                JsonNode root = MAPPER.readTree(canonical);
                JsonNode cutoff = root.path("meta").path("dataCutoffAt");
                if (!cutoff.isMissingNode() && !cutoff.isNull()) {
                    dataCutoffAt = cutoff.asText();
                }
                JsonNode siloNode = root.path("source").path("silo");
                if (siloNode.isMissingNode() || siloNode.isNull() || siloNode.asText().isBlank()) {
                    siloNode = root.path("silo");
                }
                if (!siloNode.isMissingNode() && !siloNode.isNull()) {
                    silo = siloNode.asText();
                }
                if (includeContent) {
                    content = MAPPER.convertValue(root, Object.class);
                }
            } catch (ResultSnapshotException ex) {
                throw ex;
            } catch (Exception ex) {
                if (includeContent) {
                    throw ResultSnapshotException.hashMismatch();
                }
                ok = false;
            }
        }

        return ResultSnapshotResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .resultNo(po.getResultNo())
                .status(po.getStatus())
                .versionSeq(po.getVersionSeq())
                .portfolioVersion(po.getPortfolioVersion())
                .dataCutoffAt(dataCutoffAt)
                .contentSha256(po.getContentSha256())
                .portfolioInputHash(po.getPortfolioInputHash())
                .silo(silo)
                .createdAt(po.getCreatedAt())
                .integrityOk(ok)
                .contentCanonical(includeContent ? canonical : null)
                .content(content)
                .build();
    }
}
