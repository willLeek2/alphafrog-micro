package world.willfrog.agent.tools.router;

import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ToolRouter 单元测试共用的小工具：给直接 new 出来的路由器装上「旧形态运行」替身，
 * 让入口权限二次校验按旧形态放行，既有工具路由用例不因权限校验接入而失败。
 */
final class ToolRouterTestCaseSupport {

    private ToolRouterTestCaseSupport() {
    }

    /** 旧形态运行扩展信息：合法 JSON 对象，没有 allowed_tools，也没有 form_experiment。 */
    static final String LEGACY_EXT = "{}";

    /** 按需返回一条旧形态运行（编号与请求编号一致）的 Mapper 替身。 */
    static AgentRunMapper legacyRunMapper() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById(anyString())).thenAnswer(invocation -> {
            AgentRun run = new AgentRun();
            run.setId(invocation.getArgument(0));
            run.setExt(LEGACY_EXT);
            return run;
        });
        return mapper;
    }

    /** 把旧形态运行替身装进路由器。 */
    static void installLegacyRun(ToolRouter router) {
        ReflectionTestUtils.setField(router, "agentRunMapper", legacyRunMapper());
    }
}
