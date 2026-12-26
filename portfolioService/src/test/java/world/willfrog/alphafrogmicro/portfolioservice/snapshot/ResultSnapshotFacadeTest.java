package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResultSnapshotFacadeTest {

    @Mock
    private ResultSnapshotWriter writer;
    @Mock
    private ResultSnapshotRecovery recovery;

    @Test
    void recoversAfterUniqueConflict() {
        ResultSnapshotFacade facade = new ResultSnapshotFacade(writer, recovery);
        CreateResultSnapshotCommand command = new CreateResultSnapshotCommand(
                22L, "user-1", "2026-12-26", "MANUAL", "a".repeat(64), "k");
        when(writer.create(command)).thenThrow(new DuplicateKeyException("result_no"));
        ResultSnapshotPo recovered = new ResultSnapshotPo();
        recovered.setId(8L);
        when(recovery.recover(command)).thenReturn(recovered);

        ResultSnapshotPo result = facade.create(command);
        assertEquals(8L, result.getId());
        verify(recovery).recover(command);
    }
}
