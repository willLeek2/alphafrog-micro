package world.willfrog.agent.tools.sandboxjob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisCapacityService;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservationState;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisResourceClass;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 第二版等待成员派发与适配器登记。 */
class SandboxToolJobLifecycleTest {

    @Test
    void registryRejectsDuplicateDistinctBundle() {
        SandboxJobAdapterRegistry.clearForTests();
        SandboxJobAdapters bundle = new SandboxJobAdapters(
                new StubRequestAdapter("toolA"), null, null, null);
        SandboxJobAdapterRegistry.register(bundle);
        assertTrue(SandboxJobAdapterRegistry.find("toolA").isPresent());
        assertTrue(SandboxJobAdapterRegistry.find("missing").isEmpty());
        SandboxJobAdapters another = new SandboxJobAdapters(
                new StubRequestAdapter("toolA"), null, null, null);
        assertThrows(IllegalStateException.class, () -> SandboxJobAdapterRegistry.register(another));
        SandboxJobAdapterRegistry.clearForTests();
    }

    @Test
    @SuppressWarnings("unchecked")
    void pythonMemberPersistsCompleteRequestBeforeCreateAndPreservesWorkspaceRefusal() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity("run-1", "call-1", 1);
        DataAnalysisReservation reservation = new DataAnalysisReservation(identity.reservationId(), identity,
                DataAnalysisResourceClass.STANDARD, 1, DataAnalysisReservationState.PREPARING,
                null, Instant.now());
        DataAnalysisEstimate estimate = new DataAnalysisEstimate(0, 0, 0, 0, 0,
                List.of(), DataAnalysisResourceClass.STANDARD, 1);
        String digest = "sha256:" + "a".repeat(64);
        CanonicalSandboxCreateSpec spec = new CanonicalSandboxCreateSpec(
                CanonicalSandboxCreateSpec.CURRENT_SCHEMA_VERSION, identity.operationId(),
                digest, digest, DataAnalysisResourceClass.STANDARD, 1024, 30_000,
                "python-test", digest, digest);
        DataAnalysisCapacityService capacity = mock(DataAnalysisCapacityService.class);
        WaitGroupStore members = mock(WaitGroupStore.class);
        SandboxJobRunnerAdapter<String, String, String> runner = mock(SandboxJobRunnerAdapter.class);
        when(capacity.reserve(identity, estimate)).thenReturn(reservation);
        when(members.recordMemberPreparing(eq(1L), eq("member-1"),
                eq(identity.operationId()), anyString())).thenReturn(true);
        when(members.recordMemberWorkspaceRefusal(eq(1L), eq("member-1"),
                eq(identity.operationId()), eq(spec.requestFingerprint()), anyString())).thenReturn(true);
        when(runner.createTask("complete-request")).thenReturn("refused");
        when(runner.workspaceRefusalCodeOf("refused")).thenReturn("WORKSPACE_DIRTY");
        when(runner.lookupRaw(identity.operationId())).thenReturn("absent");
        when(runner.verdictFromLookupForMemberPath("absent", spec.requestFingerprint(), ""))
                .thenReturn(new SandboxCreateVerdict.Absent("not found"));
        SandboxJobRequestAdapter<String> requestAdapter = new StubRequestAdapter("executePython") {
            @Override public String durableCreateRequestJson(String request) { return request; }
            @Override public String enrichWithCapacity(String request, DataAnalysisReservation ignored,
                    DataAnalysisEstimate ignoredEstimate, CanonicalSandboxCreateSpec ignoredSpec) {
                return "complete-request";
            }
        };
        var deps = new SandboxToolJobLifecycle.LifecycleDeps(
                capacity, null, members, null, new SandboxJobObservability(null),
                mapper, 1000, 500, 1500);
        var member = new WaitGroupMemberExecutionContext.Snapshot(
                "run-1", 1L, "member-1", 0, "call-1", identity.operationId(), "segment");

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> SandboxToolJobLifecycle.dispatchWaitGroupMember(deps,
                        new SandboxToolJobLifecycle.WaitGroupDispatchRequest<>(
                                member, identity, spec, estimate, "base", requestAdapter, runner,
                                "executePython", System.currentTimeMillis(), null)));

        WaitMemberDispatchProof proof = pending.getProof();
        assertEquals(WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, proof.schemaVersion());
        assertEquals("complete-request", proof.createRequestJson());
        assertEquals("WORKSPACE_DIRTY", proof.workspaceRefusalCode());
        var order = inOrder(members, runner);
        order.verify(members).recordMemberPreparing(eq(1L), eq("member-1"),
                eq(identity.operationId()), anyString());
        order.verify(runner).createTask("complete-request");
        verify(members).recordMemberWorkspaceRefusal(eq(1L), eq("member-1"),
                eq(identity.operationId()), eq(spec.requestFingerprint()), anyString());
    }

    private static class StubRequestAdapter implements SandboxJobRequestAdapter<String> {
        private final String toolName;
        StubRequestAdapter(String toolName) { this.toolName = toolName; }
        @Override public String toolName() { return toolName; }
        @Override public CanonicalSandboxCreateSpec buildCanonicalSpec(String request) { return null; }
        @Override public String enrichWithCapacity(String request,
                DataAnalysisReservation reservation,
                DataAnalysisEstimate estimate,
                CanonicalSandboxCreateSpec spec) { return request; }
        @Override public String requestFingerprint(String request) { return "fp"; }
        @Override public String operationId(String request) { return "op-" + request; }
        @Override public String parseStoredCreateRequest(String createRequestJson) { return createRequestJson; }
        @Override public String payloadPreview(String createRequestJson) { return ""; }
    }
}
