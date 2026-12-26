package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;

import java.sql.SQLException;

@Component
public class ResultSnapshotFacade {
    private final ResultSnapshotWriter writer;
    private final ResultSnapshotRecovery recovery;

    public ResultSnapshotFacade(ResultSnapshotWriter writer, ResultSnapshotRecovery recovery) {
        this.writer = writer;
        this.recovery = recovery;
    }

    public ResultSnapshotPo create(CreateResultSnapshotCommand command) {
        try {
            return writer.create(command);
        } catch (DataIntegrityViolationException ex) {
            if (!isUniqueViolation(ex)) {
                throw ex;
            }
            return recovery.recover(command);
        }
    }

    static boolean isUniqueViolation(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            if (current instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
