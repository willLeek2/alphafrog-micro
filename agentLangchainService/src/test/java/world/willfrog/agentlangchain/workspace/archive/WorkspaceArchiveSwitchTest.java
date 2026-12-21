package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchivePruneMapper;
import world.willfrog.agent.tools.python.WorkspaceArchiveRestorePort;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 归档编排、上传线程池、终态监听与恢复端口的类级条件：
 * 缺省关闭；仅打开归档开关时也不加载；提供方与归档开关都打开时才加载编排相关 Bean。
 * 恢复端口只看提供方开关。
 */
class WorkspaceArchiveSwitchTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withBean(AgentRunMapper.class, () -> mock(AgentRunMapper.class))
                .withBean(WorkspaceArchiveJobMapper.class, () -> mock(WorkspaceArchiveJobMapper.class))
                .withBean(WorkspaceArchivePruneMapper.class, () -> mock(WorkspaceArchivePruneMapper.class))
                .withBean(RunOwnershipGateway.class, () -> mock(RunOwnershipGateway.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withUserConfiguration(
                        WorkspaceArchiveExecutorConfig.class,
                        WorkspaceArchiveOrchestrator.class,
                        WorkspaceArchiveFinalizedEventListener.class,
                        DubboWorkspaceArchiveRestorePort.class);
    }

    @Test
    void defaultOffDoesNotLoadArchiveOrRestoreBeans() {
        runner().run(ctx -> {
            assertThat(ctx).doesNotHaveBean("workspaceArchiveExecutor");
            assertThat(ctx).doesNotHaveBean(WorkspaceArchiveOrchestrator.class);
            assertThat(ctx).doesNotHaveBean(WorkspaceArchiveFinalizedEventListener.class);
            assertThat(ctx).doesNotHaveBean(DubboWorkspaceArchiveRestorePort.class);
            assertThat(ctx).doesNotHaveBean(WorkspaceArchiveRestorePort.class);
        });
    }

    @Test
    void archiveEnabledWithoutProviderDoesNotLoadArchiveOrRestoreBeans() {
        runner().withPropertyValues(
                        "agent.langchain.provider.enabled=false",
                        "agent.workspace.archive-enabled=true")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean("workspaceArchiveExecutor");
                    assertThat(ctx).doesNotHaveBean(WorkspaceArchiveOrchestrator.class);
                    assertThat(ctx).doesNotHaveBean(WorkspaceArchiveFinalizedEventListener.class);
                    assertThat(ctx).doesNotHaveBean(DubboWorkspaceArchiveRestorePort.class);
                    assertThat(ctx).doesNotHaveBean(WorkspaceArchiveRestorePort.class);
                });
    }

    @Test
    void providerAndArchiveEnabledLoadArchiveAndRestoreBeans() {
        runner().withPropertyValues(
                        "agent.langchain.provider.enabled=true",
                        "agent.workspace.archive-enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasBean("workspaceArchiveExecutor");
                    assertThat(ctx).hasSingleBean(WorkspaceArchiveOrchestrator.class);
                    assertThat(ctx).hasSingleBean(WorkspaceArchiveFinalizedEventListener.class);
                    assertThat(ctx).hasSingleBean(DubboWorkspaceArchiveRestorePort.class);
                    assertThat(ctx).hasSingleBean(WorkspaceArchiveRestorePort.class);
                });
    }
}
