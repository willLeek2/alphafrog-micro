package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioInputVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotStatusLogPo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioInputVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotStatusLogMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

@Component
public class ResultSnapshotWriter {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final PortfolioMapper portfolioMapper;
    private final ValuationService valuationService;
    private final ResultSnapshotMapper snapshotMapper;
    private final ResultSnapshotStatusLogMapper statusLogMapper;
    private final PortfolioInputVersionMapper inputVersionMapper;
    private final ResultSnapshotAssembler assembler;
    private final ResultSnapshotFreezeSupport freezeSupport;
    private final Clock clock;

    @Autowired
    public ResultSnapshotWriter(PortfolioMapper portfolioMapper,
                                ValuationService valuationService,
                                ResultSnapshotMapper snapshotMapper,
                                ResultSnapshotStatusLogMapper statusLogMapper,
                                PortfolioInputVersionMapper inputVersionMapper,
                                ResultSnapshotAssembler assembler,
                                ResultSnapshotFreezeSupport freezeSupport) {
        this(portfolioMapper, valuationService, snapshotMapper, statusLogMapper, inputVersionMapper,
                assembler, freezeSupport, Clock.system(SHANGHAI));
    }

    ResultSnapshotWriter(PortfolioMapper portfolioMapper,
                         ValuationService valuationService,
                         ResultSnapshotMapper snapshotMapper,
                         ResultSnapshotStatusLogMapper statusLogMapper,
                         PortfolioInputVersionMapper inputVersionMapper,
                         ResultSnapshotAssembler assembler,
                         ResultSnapshotFreezeSupport freezeSupport,
                         Clock clock) {
        this.portfolioMapper = portfolioMapper;
        this.valuationService = valuationService;
        this.snapshotMapper = snapshotMapper;
        this.statusLogMapper = statusLogMapper;
        this.inputVersionMapper = inputVersionMapper;
        this.assembler = assembler;
        this.freezeSupport = freezeSupport;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ResultSnapshotPo create(CreateResultSnapshotCommand command) {
        try {
            return createLocked(command);
        } catch (RuntimeException ex) {
            if (isLockTimeout(ex)) {
                throw ResultSnapshotException.conflict(ResultSnapshotCodes.ERROR_PLEASE_RETRY, "请重试");
            }
            throw ex;
        }
    }

    private ResultSnapshotPo createLocked(CreateResultSnapshotCommand command) {
        snapshotMapper.applyLockTimeout();
        Long locked = portfolioMapper.lockActive(command.portfolioId(), command.userId());
        if (locked == null) {
            PortfolioPo existing = portfolioMapper.findAnyByIdAndUser(command.portfolioId(), command.userId());
            if (existing != null && "archived".equals(existing.getStatus())) {
                throw ResultSnapshotException.conflict(
                        ResultSnapshotCodes.ERROR_ARCHIVED_PORTFOLIO_READONLY, "组合已归档，不能再保存结果");
            }
            throw ResultSnapshotException.notFound("组合不存在");
        }

        if (!PortfolioConstants.SILO_MANUAL.equals(command.silo())) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }

        LocalDate valuationDate = valuationService.resolveDate(command.valuationDate());
        ValuationService.ManualLedger ledger = valuationService.valuateManual(
                command.portfolioId(), command.userId(), valuationDate.toString());
        ResultSnapshotAssembler.AssembledContent assembled = freezeSupport.freeze(ledger);
        String viewSha256 = FrozenInputCanonicalizer.sha256Hex(assembled.contentCanonical());
        if (!viewSha256.equals(command.expectedContentSha256())) {
            throw ResultSnapshotException.conflict(ResultSnapshotCodes.ERROR_CONTENT_CHANGED, "估值已变化，请刷新后重新确认");
        }

        String versionChainId = ResultSnapshotCodes.versionChainId(command.portfolioId());
        int portfolioVersion = resolvePortfolioVersion(command, assembled.portfolioInputHash());
        if (portfolioVersion <= 0) {
            throw ResultSnapshotException.badRequest("参数格式错误");
        }
        String contentCanonical = assembler.withPortfolioVersion(assembled.contentCanonical(), portfolioVersion);
        String contentSha256 = FrozenInputCanonicalizer.sha256Hex(contentCanonical);

        OffsetDateTime now = OffsetDateTime.now(clock);
        LocalDate saveDate = now.atZoneSameInstant(SHANGHAI).toLocalDate();
        long userCount = snapshotMapper.countByUserId(command.userId());
        String resultNo = "R-" + command.userId() + "-" + saveDate + "-" + (userCount + 1);

        Integer maxSeq = snapshotMapper.maxVersionSeq(versionChainId);
        int versionSeq = (maxSeq == null ? 0 : maxSeq) + 1;

        ResultSnapshotPo previous = snapshotMapper.findLatestByChain(versionChainId);
        int attemptNo = 1;
        if (previous != null && assembled.portfolioInputHash().equals(previous.getPortfolioInputHash())) {
            attemptNo = previous.getAttemptNo() == null ? 1 : previous.getAttemptNo();
        } else if (previous != null) {
            attemptNo = (previous.getAttemptNo() == null ? 1 : previous.getAttemptNo()) + 1;
        }

        ResultSnapshotPo available = snapshotMapper.findAvailableByChain(versionChainId);
        String demoteReason = ResultSnapshotCodes.REASON_SAME_INPUT_HASH;
        if (available != null) {
            boolean sameHash = assembled.portfolioInputHash().equals(available.getPortfolioInputHash());
            demoteReason = sameHash
                    ? ResultSnapshotCodes.REASON_SAME_INPUT_HASH
                    : ResultSnapshotCodes.REASON_INPUT_HASH_CHANGED;
            snapshotMapper.demoteAvailable(available.getId(), ResultSnapshotCodes.STATUS_SUPERSEDED, now);
        }

        ResultSnapshotPo po = new ResultSnapshotPo();
        po.setUserId(command.userId());
        po.setPortfolioId(command.portfolioId());
        po.setResultNo(resultNo);
        po.setResultCategory(ResultSnapshotCodes.CATEGORY_MANUAL_TRADE_VALUATION);
        po.setResultKind(ResultSnapshotCodes.KIND_POINT_IN_TIME);
        po.setVersionChainId(versionChainId);
        po.setVersionSeq(versionSeq);
        po.setStatus(ResultSnapshotCodes.STATUS_AVAILABLE);
        po.setStatusChangedAt(now);
        po.setAttemptNo(attemptNo);
        po.setPortfolioVersion(portfolioVersion);
        po.setPortfolioInputHash(assembled.portfolioInputHash());
        po.setContentCanonical(contentCanonical);
        po.setContentSha256(contentSha256);
        po.setIdempotencyKey(command.idempotencyKey());
        po.setCreatedAt(now);
        snapshotMapper.insert(po);

        if (available != null) {
            snapshotMapper.setSupersededBySnapshotId(available.getId(), po.getId());
            insertLog(available.getId(), command.userId(), ResultSnapshotCodes.STATUS_AVAILABLE,
                    ResultSnapshotCodes.STATUS_SUPERSEDED, demoteReason);
        }
        insertLog(po.getId(), command.userId(), null, ResultSnapshotCodes.STATUS_AVAILABLE,
                ResultSnapshotCodes.REASON_SNAPSHOT_CREATED);
        return po;
    }

    private int resolvePortfolioVersion(CreateResultSnapshotCommand command, String inputHash) {
        PortfolioInputVersionPo existing = inputVersionMapper.findByPortfolioAndHash(command.portfolioId(), inputHash);
        if (existing != null) {
            return existing.getVersionNo();
        }
        Integer max = inputVersionMapper.maxVersionNo(command.portfolioId());
        int next = (max == null ? 0 : max) + 1;
        PortfolioInputVersionPo row = new PortfolioInputVersionPo();
        row.setPortfolioId(command.portfolioId());
        row.setUserId(command.userId());
        row.setVersionNo(next);
        row.setInputHash(inputHash);
        inputVersionMapper.insert(row);
        return next;
    }

    private void insertLog(Long snapshotId, String userId, String fromStatus, String toStatus, String reason) {
        ResultSnapshotStatusLogPo log = new ResultSnapshotStatusLogPo();
        log.setSnapshotId(snapshotId);
        log.setUserId(userId);
        log.setFromStatus(fromStatus);
        log.setToStatus(toStatus);
        log.setReason(reason);
        statusLogMapper.insert(log);
    }

    static boolean isLockTimeout(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof QueryTimeoutException || current instanceof CannotAcquireLockException) {
                return true;
            }
            if (current instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                return true;
            }
            if (current instanceof DataAccessException && current.getMessage() != null
                    && current.getMessage().contains("lock_timeout")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
