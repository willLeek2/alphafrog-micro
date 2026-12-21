package world.willfrog.alphafrogmicro.common.dao.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceArchiveQueryDaoTest {

    @Test
    void uuidValidationRejectsBlankAndNonUuid() {
        assertFalse(WorkspaceArchiveQueryDao.isUuid(null));
        assertFalse(WorkspaceArchiveQueryDao.isUuid(""));
        assertFalse(WorkspaceArchiveQueryDao.isUuid("run-1"));
        assertTrue(WorkspaceArchiveQueryDao.isUuid("11111111-1111-1111-1111-111111111111"));
    }
}
