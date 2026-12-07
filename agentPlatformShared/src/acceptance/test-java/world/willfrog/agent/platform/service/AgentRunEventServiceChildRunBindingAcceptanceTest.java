package world.willfrog.agent.platform.service;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.childrun.ChildRunAcceptanceControls;
import world.willfrog.agent.platform.entity.AgentRun;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 子运行创建时按父请求里的绑定挂上控制编号：依赖真正的绑定解析规则，只在验收构建
 * （打开 {@code beta-acceptance}）里编译与执行。
 *
 * <p>这条用例原来在默认测试里；绑定解析规则迁出生产源码后，默认构建里不再有它，所以迁到这里。
 * 用例正文与迁出前逐字相同，替身与准备代码来自 {@link AgentRunEventServiceTestSupport}。</p>
 */
@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceChildRunBindingAcceptanceTest extends AgentRunEventServiceTestSupport {

    /** 验收构建里子运行控制绑定用真正的解析规则；默认构建里是永远返回空的实现。 */
    @BeforeEach
    void installAcceptanceChildRunBinding() {
        service = buildService(ChildRunAcceptanceControls::controlFor);
    }

    @Test
    void childControlsFollowExactParentSpawnMembers() throws Exception {
        AgentRun parent = parentWithContext("""
                {"acceptanceFixtureId":"parent-fixture","acceptanceControlId":"parent-control",
                 "childAcceptanceControls":[
                   {"for":{"planGeneration":1,"nodeId":"branch-a","nodeAttempt":0,
                           "segmentSequence":2,"modelTurn":3,"memberSeq":0,"toolCallId":"call-a"},
                    "acceptanceControlId":"control-a"},
                   {"for":{"planGeneration":1,"nodeId":"branch-a","nodeAttempt":0,
                           "segmentSequence":2,"modelTurn":3,"memberSeq":1,"toolCallId":"call-b"},
                    "acceptanceControlId":"control-b"}]}
                """);

        AgentRun first = createChild(parent, "child-a", member(1, "branch-a", 0, 2, 3, 0, "call-a"));
        AgentRun second = createChild(parent, "child-b", member(1, "branch-a", 0, 2, 3, 1, "call-b"));
        AgentRun anotherTurn = createChild(parent, "child-later",
                member(1, "branch-a", 0, 2, 4, 0, "call-a"));

        assertEquals("control-a", childContext(first).path("acceptanceControlId").asText());
        assertEquals("control-b", childContext(second).path("acceptanceControlId").asText());
        assertFalse(childContext(anotherTurn).has("acceptanceControlId"));
        for (AgentRun child : List.of(first, second, anotherTurn)) {
            var context = childContext(child);
            assertFalse(context.has("acceptanceFixtureId"));
            assertFalse(context.has("childAcceptanceControls"));
            assertEquals("AUTO", objectMapper.readTree(child.getExt()).path("execution_mode").asText());
        }
    }

    private AgentRun parentWithContext(String contextJson) {
        AgentRun parent = new AgentRun();
        parent.setId("parent-run");
        parent.setUserId("user-1");
        parent.setDeploymentId(DEPLOYMENT_ID);
        parent.setDeploymentGenerationId(DEPLOYMENT_GENERATION_ID);
        parent.setSchedulerVersion("DUAL_POOL_V2");
        parent.setExt("{\"context_json\":" + objectMapper.valueToTree(contextJson) + "}");
        return parent;
    }

    private com.fasterxml.jackson.databind.JsonNode childContext(AgentRun run) throws Exception {
        return objectMapper.readTree(objectMapper.readTree(run.getExt()).path("context_json").asText());
    }
}
