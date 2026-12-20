package world.willfrog.alphafrogmicro.frontend.service.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminOperationAuditDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationAuditLog;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleConfig;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleSettings;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminOperationAuditServiceTest {

    private AdminOperationAuditDao auditDao;
    private UserDao userDao;
    private AdminOperationAuditService service;

    @BeforeEach
    void setUp() {
        auditDao = mock(AdminOperationAuditDao.class);
        userDao = mock(UserDao.class);
        AdminConsoleConfig config = mock(AdminConsoleConfig.class);
        when(config.current()).thenReturn(AdminConsoleSettings.DEFAULT);
        service = new AdminOperationAuditService(auditDao, config, userDao, new ObjectMapper());
    }

    @Test
    void recordInsertsRowWithDefaultRetentionAndDropsSecrets() {
        service.record("7", "admin", AdminOperationActions.ENTRY_ADMIN,
                AdminOperationActions.RUN_START, AdminOperationActions.TARGET_AGENT_RUN, "run-1",
                AdminOperationActions.RESULT_SUCCESS, Map.of("password", "secret", "ok", "1"));

        ArgumentCaptor<AdminOperationAuditLog> captor = ArgumentCaptor.forClass(AdminOperationAuditLog.class);
        verify(auditDao).insert(captor.capture());
        AdminOperationAuditLog row = captor.getValue();
        assertEquals("7", row.getOperatorId());
        assertEquals("admin", row.getOperatorUsername());
        assertEquals(AdminOperationActions.ENTRY_ADMIN, row.getEntry());
        assertEquals(AdminOperationActions.RUN_START, row.getAction());
        assertEquals(AdminOperationActions.RESULT_SUCCESS, row.getResult());
        assertEquals(180, row.getRetentionDays());
        assertFalse(row.getDetailJson().contains("secret"));
        assertTrue(row.getDetailJson().contains("ok"));
        assertTrue(row.getAuditId() != null && row.getAuditId().length() == 32);
    }

    @Test
    void recordWriteDeniedUsesDeniedResult() {
        User user = new User();
        user.setUserId(8L);
        user.setUsername("reader");
        service.recordWriteDenied(user, AdminOperationActions.FETCH_JOB_CREATE,
                AdminOperationActions.TARGET_FETCH_JOB, "job-1");

        ArgumentCaptor<AdminOperationAuditLog> captor = ArgumentCaptor.forClass(AdminOperationAuditLog.class);
        verify(auditDao).insert(captor.capture());
        AdminOperationAuditLog row = captor.getValue();
        assertEquals("8", row.getOperatorId());
        assertEquals("reader", row.getOperatorUsername());
        assertEquals(AdminOperationActions.WRITE_DENIED, row.getAction());
        assertEquals(AdminOperationActions.RESULT_DENIED, row.getResult());
        assertEquals(AdminOperationActions.TARGET_FETCH_JOB, row.getTargetType());
        assertEquals("job-1", row.getTargetId());
        assertTrue(row.getDetailJson().contains(AdminOperationActions.FETCH_JOB_CREATE));
    }

    @Test
    void recordReadDeniedUsesReadDeniedAction() {
        User user = new User();
        user.setUserId(8L);
        user.setUsername("reader");
        service.recordReadDenied(user, "GET /admin/overall",
                AdminOperationActions.TARGET_USER, "");

        ArgumentCaptor<AdminOperationAuditLog> captor = ArgumentCaptor.forClass(AdminOperationAuditLog.class);
        verify(auditDao).insert(captor.capture());
        AdminOperationAuditLog row = captor.getValue();
        assertEquals(AdminOperationActions.READ_DENIED, row.getAction());
        assertEquals(AdminOperationActions.RESULT_DENIED, row.getResult());
        assertTrue(row.getDetailJson().contains("GET /admin/overall"));
    }

    @Test
    void recordFetchActionWritesUsernameNotNumericUserId() {
        User user = new User();
        user.setUserId(99L);
        user.setUsername("alice");
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(user));

        service.recordFetchAction(
                AdminOperationActions.FETCH_JOB_CREATE,
                AdminOperationActions.TARGET_FETCH_JOB,
                "job-new",
                "alice",
                Map.of("mode", "tasks"));

        ArgumentCaptor<AdminOperationAuditLog> captor = ArgumentCaptor.forClass(AdminOperationAuditLog.class);
        verify(auditDao).insert(captor.capture());
        AdminOperationAuditLog row = captor.getValue();
        assertEquals("99", row.getOperatorId());
        assertEquals("alice", row.getOperatorUsername());
        assertEquals(AdminOperationActions.FETCH_JOB_CREATE, row.getAction());
        assertEquals("job-new", row.getTargetId());
    }
}
