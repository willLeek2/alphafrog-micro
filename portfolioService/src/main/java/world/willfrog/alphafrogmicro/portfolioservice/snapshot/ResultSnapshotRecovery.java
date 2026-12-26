package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;

@Component
public class ResultSnapshotRecovery {
    private final ResultSnapshotMapper snapshotMapper;
    private final ResultSnapshotWriter writer;
    private final ResultSnapshotAssembler assembler;

    public ResultSnapshotRecovery(ResultSnapshotMapper snapshotMapper,
                                  ResultSnapshotWriter writer,
                                  ResultSnapshotAssembler assembler) {
        this.snapshotMapper = snapshotMapper;
        this.writer = writer;
        this.assembler = assembler;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ResultSnapshotPo recover(CreateResultSnapshotCommand command) {
        ResultSnapshotPo existing = snapshotMapper.findByIdempotencyKey(
                command.userId(), command.portfolioId(), command.idempotencyKey());
        if (existing != null) {
            return requireSameIdentity(existing, command);
        }
        try {
            return writer.create(command);
        } catch (DataIntegrityViolationException ex) {
            if (!ResultSnapshotFacade.isUniqueViolation(ex)) {
                throw ex;
            }
            throw ResultSnapshotException.conflict(ResultSnapshotCodes.ERROR_PLEASE_RETRY, "请重试");
        }
    }

    ResultSnapshotPo requireSameIdentity(ResultSnapshotPo existing, CreateResultSnapshotCommand command) {
        ResultSnapshotAssembler.FrozenIdentity identity = assembler.identityOfStored(
                existing.getContentCanonical(), existing.getContentSha256());
        boolean same = identity.viewContentSha256().equals(command.expectedContentSha256())
                && identity.valuationDate().equals(command.valuationDate())
                && identity.silo().equals(command.silo());
        if (!same) {
            throw ResultSnapshotException.conflict(
                    ResultSnapshotCodes.ERROR_IDEMPOTENCY_KEY_CONFLICT, "该保存请求与已有结果冲突");
        }
        return existing;
    }
}
