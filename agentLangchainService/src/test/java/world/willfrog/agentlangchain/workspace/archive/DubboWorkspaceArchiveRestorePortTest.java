package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.RestoreWorkspaceVersionResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DubboWorkspaceArchiveRestorePortTest {

    private final PythonSandboxService sandbox = mock(PythonSandboxService.class);
    private final DubboWorkspaceArchiveRestorePort port =
            new DubboWorkspaceArchiveRestorePort(new ObjectMapper());

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(port, "sandbox", sandbox);
        ReflectionTestUtils.setField(port, "ossEndpoint", "https://oss.example.test");
        ReflectionTestUtils.setField(port, "ossBucket", "bucket");
        ReflectionTestUtils.setField(port, "ossAccessKeyId", "id");
        ReflectionTestUtils.setField(port, "ossAccessKeySecret", "secret");
        port.sleeper = millis -> {
        };
    }

    @Test
    void waitsOnBusyUntilExisting() {
        AtomicInteger calls = new AtomicInteger();
        when(sandbox.restoreWorkspaceVersion(any())).thenAnswer(invocation -> {
            if (calls.getAndIncrement() == 0) {
                return RestoreWorkspaceVersionResponse.newBuilder()
                        .setResult("BUSY")
                        .setError("restore already in progress")
                        .build();
            }
            return RestoreWorkspaceVersionResponse.newBuilder()
                    .setResult("EXISTING")
                    .setRestoredVersionId("11111111-1111-1111-1111-111111111111")
                    .build();
        });

        assertDoesNotThrow(() -> port.restoreIfNeeded(run(), "workspace-1", "gen-1"));
        verify(sandbox, times(2)).restoreWorkspaceVersion(any());
    }

    @Test
    void rejectedIsNotBusyAndNotSuccess() {
        when(sandbox.restoreWorkspaceVersion(any())).thenReturn(
                RestoreWorkspaceVersionResponse.newBuilder()
                        .setResult("REJECTED")
                        .setError("archive rejected: prefix mismatch")
                        .build());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> port.restoreIfNeeded(run(), "workspace-1", "gen-1"));
        assertTrue(thrown.getMessage().contains("archive rejected"));
        verify(sandbox, times(1)).restoreWorkspaceVersion(any());
    }

    @Test
    void missingIsNotSuccess() {
        when(sandbox.restoreWorkspaceVersion(any())).thenReturn(
                RestoreWorkspaceVersionResponse.newBuilder()
                        .setResult("MISSING")
                        .setError("workspace not found")
                        .build());

        assertThrows(IllegalStateException.class, () -> port.restoreIfNeeded(run(), "workspace-1", "gen-1"));
    }

    private static AgentRun run() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_version_id\":\"11111111-1111-1111-1111-111111111111\","
                + "\"workspace_restore_object_key\":\"alphafrog-sandbox-v1/run-1/v.tgz\"}");
        return run;
    }
}
