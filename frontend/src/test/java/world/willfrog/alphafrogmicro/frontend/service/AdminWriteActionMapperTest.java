package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AdminWriteActionMapperTest {

    @Test
    void mapsCreateJob() {
        AdminWriteActionMapper.MappedAction mapped =
                AdminWriteActionMapper.from("POST", "/admin/fetch-jobs");
        assertEquals(AdminOperationActions.FETCH_JOB_CREATE, mapped.intendedAction());
        assertEquals(AdminOperationActions.TARGET_FETCH_JOB, mapped.targetType());
        assertEquals("", mapped.targetId());
    }

    @Test
    void mapsCancelAndDeleteJob() {
        AdminWriteActionMapper.MappedAction cancel =
                AdminWriteActionMapper.from("POST", "/admin/fetch-jobs/job-1:cancel");
        assertEquals(AdminOperationActions.FETCH_JOB_CANCEL, cancel.intendedAction());
        assertEquals("job-1", cancel.targetId());

        AdminWriteActionMapper.MappedAction delete =
                AdminWriteActionMapper.from("DELETE", "/admin/fetch-jobs/job-2");
        assertEquals(AdminOperationActions.FETCH_JOB_DELETE, delete.intendedAction());
        assertEquals("job-2", delete.targetId());
    }

    @Test
    void mapsRetryAndCreateTask() {
        AdminWriteActionMapper.MappedAction retryJob =
                AdminWriteActionMapper.from("POST", "/admin/fetch-jobs/job-3:retry-failures");
        assertEquals(AdminOperationActions.FETCH_JOB_RETRY_FAILURES, retryJob.intendedAction());
        assertEquals("job-3", retryJob.targetId());

        AdminWriteActionMapper.MappedAction createTask =
                AdminWriteActionMapper.from("POST", "/admin/fetch-tasks");
        assertEquals(AdminOperationActions.FETCH_TASK_CREATE, createTask.intendedAction());
        assertEquals(AdminOperationActions.TARGET_FETCH_TASK, createTask.targetType());

        AdminWriteActionMapper.MappedAction retryTask =
                AdminWriteActionMapper.from("POST", "/admin/fetch-tasks:retry");
        assertEquals(AdminOperationActions.FETCH_TASK_RETRY, retryTask.intendedAction());
    }

    @Test
    void mapsAuditExportSubmit() {
        AdminWriteActionMapper.MappedAction mapped =
                AdminWriteActionMapper.from("POST", "/admin/console/audit-exports");
        assertEquals(AdminOperationActions.AUDIT_EXPORT_REQUEST, mapped.intendedAction());
        assertEquals(AdminOperationActions.TARGET_AUDIT_EXPORT, mapped.targetType());
        assertEquals("", mapped.targetId());
    }

    @Test
    void mapsConsoleRunTraceGets() {
        AdminWriteActionMapper.MappedAction list =
                AdminWriteActionMapper.from("GET", "/admin/console/agent-runs");
        assertEquals(AdminOperationActions.RUN_TRACE_VIEW, list.intendedAction());
        assertEquals(AdminOperationActions.TARGET_AGENT_RUN, list.targetType());
        assertEquals("", list.targetId());

        AdminWriteActionMapper.MappedAction summary =
                AdminWriteActionMapper.from("GET", "/admin/console/agent-runs/run-1");
        assertEquals(AdminOperationActions.RUN_TRACE_VIEW, summary.intendedAction());
        assertEquals("run-1", summary.targetId());

        AdminWriteActionMapper.MappedAction call =
                AdminWriteActionMapper.from("GET", "/admin/console/agent-runs/run-1/trace-call");
        assertEquals(AdminOperationActions.RUN_TRACE_CALL_VIEW, call.intendedAction());
        assertEquals("run-1", call.targetId());
    }

    @Test
    void mapsAuditExportDownload() {
        AdminWriteActionMapper.MappedAction mapped =
                AdminWriteActionMapper.from("GET", "/admin/console/audit-exports/req-1/file");
        assertEquals("AUDIT_EXPORT_DOWNLOAD", mapped.intendedAction());
        assertEquals(AdminOperationActions.TARGET_AUDIT_EXPORT, mapped.targetType());
        assertEquals("req-1", mapped.targetId());
    }
}
