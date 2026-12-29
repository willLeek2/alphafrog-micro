package world.willfrog.agentlangchain.support;

import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.tools.router.ToolRouter;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 给直接 new 出来的 ToolRouter 装上「旧形态运行」替身，使入口权限二次校验按旧形态放行，
 * 让不涉及形态权限的既有路由测试继续聚焦自身行为。
 */
public final class LegacyRunPermissionFixture {

    private LegacyRunPermissionFixture() {
    }

    public static void install(ToolRouter router) {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById(anyString())).thenAnswer(invocation -> {
            AgentRun run = new AgentRun();
            run.setId(invocation.getArgument(0));
            run.setUserId("user-1");
            run.setExt("{}");
            return run;
        });
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);
    }
}
