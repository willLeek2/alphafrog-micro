package world.willfrog.agentlangchain.gateway;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 认领/受理入口的归属判定：本部署本泳道放行、别的泳道拒绝、部署身份缺失 fail-closed。
 * 业务包不再自己比对部署身份与泳道，全部经由本类。
 */
class RunOwnershipGatewayTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);
    private static final String OTHER_GENERATION = "gen-" + "b".repeat(64);

    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final RunOwnershipGateway gateway = new RunOwnershipGateway(
            GatewayTestFixtures.identityProvider("beta-test", GENERATION), runMapper);

    @Test
    void ownsAdmitsSameLaneRowAndRejectsAnotherLaneOrMissingRow() {
        when(runMapper.findById("run-mine")).thenReturn(run("run-mine", "beta-test", null));
        when(runMapper.findById("run-other"))
                .thenReturn(run("run-other", "beta-test", "lane-other"));

        assertThat(gateway.owns("run-mine")).isTrue();
        assertThat(gateway.owns("run-other")).isFalse();
        assertThat(gateway.owns("run-missing")).isFalse();
    }

    @Test
    void deploymentIdentityMissingFailsClosed() {
        RunOwnershipGateway failClosed = new RunOwnershipGateway(() -> {
            throw new IllegalStateException("AF_DEPLOYMENT_ID is required");
        }, runMapper);

        assertThatThrownBy(() -> failClosed.owns(run("run-mine", "beta-test", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AF_DEPLOYMENT_ID");
    }

    @Test
    void userAdmissionRejectsForeignLaneWithUserVisibleError() {
        when(runMapper.findByIdAndUserForDeployment(
                "run-other", "user-1", "beta-test", null)).thenReturn(null);

        assertThatThrownBy(() -> gateway.requireOwnedRunForUser("run-other", "user-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("原测试部署已停用");
    }

    @Test
    void userAdmissionReturnsOwnedRow() {
        AgentRun mine = run("run-mine", "beta-test", null);
        when(runMapper.findByIdAndUserForDeployment(
                "run-mine", "user-1", "beta-test", null)).thenReturn(mine);

        assertThat(gateway.requireOwnedRunForUser("run-mine", "user-1")).isSameAs(mine);
    }

    @Test
    void requireIdentityReturnsTheProcessIdentity() {
        assertThat(gateway.requireIdentity().deploymentId()).isEqualTo("beta-test");
        assertThat(gateway.requireIdentity().generationId()).isEqualTo(GENERATION);
    }

    private static AgentRun run(String id, String deploymentId, String laneTag) {
        AgentRun run = new AgentRun();
        run.setId(id);
        run.setUserId("user-1");
        run.setDeploymentId(deploymentId);
        run.setLaneTag(laneTag);
        run.setStatus(AgentRunStatus.WAITING_TOOL_JOB);
        return run;
    }


}
