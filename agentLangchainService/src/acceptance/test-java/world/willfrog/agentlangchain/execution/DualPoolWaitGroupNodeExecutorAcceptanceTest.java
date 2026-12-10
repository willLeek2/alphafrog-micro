package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicy;
import world.willfrog.agentlangchain.acceptance.AcceptanceRunReleasePolicy;
import world.willfrog.agentlangchain.acceptance.AcceptanceStageModelExtension;
import world.willfrog.agentlangchain.acceptance.FixtureCallIdentity;
import world.willfrog.agentlangchain.acceptance.FixtureCallStore;
import world.willfrog.agentlangchain.acceptance.FixtureRuleHitStore;
import world.willfrog.agentlangchain.acceptance.FrozenModelScript;
import world.willfrog.agentlangchain.acceptance.ScriptedChatModel;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 节点执行器上依赖真实放行策略与脚本模型的用例，只在验收构建（打开 {@code beta-acceptance}）里编译与执行。
 *
 * <p>这些用例原来与默认测试同在一个类里；验收类迁出生产源码后，默认构建里不再有它们用到的类，
 * 所以整段迁到这里。用例正文与迁出前逐字相同，替身与准备代码来自
 * {@link DualPoolWaitGroupNodeExecutorTestSupport}。</p>
 */
class DualPoolWaitGroupNodeExecutorAcceptanceTest extends DualPoolWaitGroupNodeExecutorTestSupport {

    /** 命中登记表的替身：验收会话通过它登记规则命中与动作，用例在这里核对登记到了什么。 */
    private final FixtureRuleHitStore ruleHits = mock(FixtureRuleHitStore.class);

    /** 验收构建里节点执行器通过阶段模型扩展把每一次模型调用报给脚本模型；默认构建里没有这一步。 */
    @BeforeEach
    void installAcceptanceExtensions() {
        executor.setStageModelExtension(new AcceptanceStageModelExtension(null));
    }

    /** 预置数据点名按失败收尾：工具当场成功，写进成员行的也是失败，并写清是场景点名的。 */
    @Test
    void aDesignatedMemberFailsEvenThoughItsToolSucceededInPlace() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "executePython", "{}"),
                toolCall("call-b", "executePython", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\",\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,\"memberSeq\":0},"
                                        + "\"fail\":\"这个场景要造一条失败成员\"}]}",
                                objectMapper)
                        .orElseThrow();

        DualPoolWaitGroupNodeExecutor.Outcome outcome =
                executor.executeSegment(firstSegment(List.of(), policy));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) outcome).groupId();
        assertThat(store.memberRows(groupId)).as("被点名的那条落失败，没被点名的照常成功")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name(), WaitMemberState.SUCCEEDED.name());
        assertThat(store.memberRows(groupId).get(0).resultRefJson)
                .as("失败原因写清是验收场景点名的")
                .contains("acceptance_fixture_designated_failure")
                .contains("这个场景要造一条失败成员");
        assertThat(store.memberRows(groupId).get(1).resultRefJson).doesNotContain("designated_failure");
        assertThat(store.events()).as("被点名的那条也算一条已结束的成员，组照样齐备")
                .anyMatch(event -> event.startsWith("group_ready:"));
    }

    /**
     * 策略要等的成员不在这一批里：预置数据写错了，建组与派发之前就停住，一个外部作业都不建。
     *
     * <p>这种等待关系永远等不到头（除了超时放行时限没人会来放行），所以它不该等到成员派发出去、名字
     * 对不上时才被发现。</p>
     */
    @Test
    void aPolicyWaitingForAMemberOutsideTheBatchStopsBeforeAnythingIsDispatched() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\",\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,\"memberSeq\":0},"
                                        + "\"releaseAfter\":[{\"memberSeq\":9}]}]}",
                                objectMapper)
                        .orElseThrow();

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of(), policy)))
                .as("预置数据自己写错了，错误码要能让验收证据直接引用")
                .hasMessageContaining("acceptance_fixture_policy_peer_unknown")
                .hasMessageContaining("memberSeq=9");
        assertThat(store.groupRows()).as("停在这一步：一个等待组、一条成员、一个外部作业都没建")
                .isEmpty();
        assertThat(store.events()).isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    /**
     * 同一个编号在下一段再出现时，只写「第 0 段」的规则不该打中它。
     *
     * <p>工具调用编号是模型给的，模型完全可能每一段都从 {@code call_1} 开始编号。规则只写编号时
     * 会连带命中下一段的成员，点名对象就不是验收场景作者想说的那一条。</p>
     */
    @Test
    void aRuleThatNamesOneSegmentDoesNotHitTheSameCallIdInTheNextSegment() {
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},
                           "fail":"这个场景要造一条失败成员"}]}
                """, objectMapper).orElseThrow();

        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        long firstGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(0), startPayload(), List.of(), policy))).groupId();

        // 下一段：模型又用了同一个编号 call-a。
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        long secondGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), policy))).groupId();

        assertThat(store.memberRows(firstGroup)).as("被点名的这一段落失败")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name());
        assertThat(store.memberRows(secondGroup)).as("下一段的同编号成员不该被这条规则打中")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.SUCCEEDED.name());
        verify(ruleHits).recordMatch(eq(RUN_ID), eq(policy.rules().get(0)), eq(firstGroup),
                eq(factsOf(0, 0, "call-a")));
        verify(ruleHits, never()).recordMatch(any(), any(), eq(secondGroup), any());
    }

    /** 两个节点各自用 {@code call-a} 时，只写一个节点的规则不该打中另一个节点。 */
    @Test
    void aRuleThatNamesOneNodeDoesNotHitAnotherNodesSameCallId() {
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},"fail":"这个节点上这条按失败算"}]}
                """, objectMapper).orElseThrow();
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));

        long otherNode = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(new NodeWorkItemIdentity(RUN_ID, GENERATION, "todo_2", 0, 0), startPayload(),
                        List.of(), policy))).groupId();

        assertThat(store.memberRows(otherNode)).as("另一个节点上的同编号成员照常成功")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.SUCCEEDED.name());
        verify(ruleHits, never()).recordMatch(any(), any(), anyLong(), any());
    }

    /**
     * 这一批里两条成员互相等（写法还不同）：拿到这一批成员就判得出这一圈，派发之前停住。
     *
     * <p>绕成圈的等待关系谁都等不到头，除了超时放行时限没有别的出路；一个外部作业都还没建出来时停住，
     * 不用还任何账。</p>
     */
    @Test
    void aWaitCycleInsideOneBatchStopsBeforeAnythingIsDispatched() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[
                  {"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},"releaseAfter":[{"memberSeq":1}]},
                  {"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":1},"releaseAfter":[{"memberSeq":0}]}]}
                """, objectMapper).orElseThrow();

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of(), policy)))
                .hasMessageContaining("acceptance_fixture_policy_ambiguous")
                .hasMessageContaining("绕成了一整圈");
        assertThat(store.groupRows()).as("停在这一步：一个等待组都没建").isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    /**
     * 策略点名要压住的成员是一个当场就出结果的工具：压住没有可等的东西，派发之前就停下。
     *
     * <p>照旧把它收成终态的话，命中的那一行已经在库里，终态核对会以为「压住过」——一次没有经历
     * 目标控制流的验收会显示证据完整。所以这一类配置在派发之前拒绝：一个等待组都没建，一件外部
     * 作业都还没建出来，原因里写清是哪条规则、哪一条成员、什么工具。</p>
     */
    @Test
    void aHoldRuleOnAnInPlaceMemberStopsBeforeDispatch() {
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "getStockDaily", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"holdUntilPoint\":\"point-a\"}]}",
                                objectMapper)
                        .orElseThrow();

        DualPoolWaitGroupNodeExecutor.Outcome outcome =
                executor.executeSegment(firstSegment(List.of(), policy));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", false);
                    assertThat(completed.resultPatch()).containsEntry("failureReason",
                            "acceptance_fixture_rule_needs_waiting_member:0:getStockDaily");
                });
        assertThat(store.groupRows()).as("停在这一步：一个等待组都没建").isEmpty();
        assertThat(dispatcher.dispatched).as("一个工具调用都没发出去").isEmpty();
        verify(ruleHits, never()).recordMatch(any(), any(), anyLong(), any());
    }

    /**
     * 点名要压住的成员是一个会转后台的工具：配置成立，照常建组、照常派发。
     *
     * <p>结果以后才回来，压住有可等的东西；「动作真的落到了它身上」由结果接收方在成员真的被压住
     * 那一刻记（那里才是动作发生的地方）。</p>
     */
    @Test
    void aHoldRuleOnABackgroundMemberStillDispatches() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"holdUntilPoint\":\"point-a\"}]}",
                                objectMapper)
                        .orElseThrow();

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        assertThat(store.memberRows(groupId)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        verify(ruleHits).recordMatch(eq(RUN_ID), eq(policy.rules().get(0)), eq(groupId),
                eq(factsOf(0, 0, "call-a")));
        verify(ruleHits, never()).recordAction(any(), anyInt(), any(), any());
    }

    /**
     * uniqueExternalTask 在下一组再打中另一条 python：成员照常派发，不按验收失败收尾。
     *
     * <p>命中表整条 Run 每条规则只留第一行。后来这条是场景 2 汇总节点那种真实业务调用，
     * 仪器不该把它的结果改写成验收错误码。越界记在已经绑定的那一行上，等场景裁决响出来。</p>
     */
    @Test
    void aLaterGroupUniqueHitStillDispatchesTheMember() {
        dispatcher.requiresOperationId = true;
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"match":"uniqueExternalTask","toolName":"executePython","holdUntilPoint":"dag-wait-a"}]}
                """, objectMapper).orElseThrow();
        when(ruleHits.recordMatch(any(), any(), anyLong(), any()))
                .thenReturn(FixtureRuleHitStore.MatchBinding.BOUND)
                .thenReturn(FixtureRuleHitStore.MatchBinding.ALREADY_BOUND_OTHER);
        FixtureRuleHitStore.RuleHit firstHit = new FixtureRuleHitStore.RuleHit(0, "holdUntilPoint",
                "uniqueExternalTask", 1L, factsOf(0, 0, "call-a"),
                OffsetDateTime.now(), null, null, null);
        when(ruleHits.hitOf(eq(RUN_ID), eq(0))).thenReturn(Optional.of(firstHit));

        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        long firstGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b", dispatchProof(RUN_ID + ":call-b:1", "task-b")));
        model.enqueue(AiMessage.from(List.of(toolCall("call-b", "executePython", "{}"))));
        long secondGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), policy))).groupId();

        assertThat(store.memberRows(firstGroup)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        assertThat(store.memberRows(secondGroup)).as("后来这条 python 照常派发，不落失败")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        verify(ruleHits).recordOverHit(eq(RUN_ID), eq(policy.rules().get(0)),
                eq(factsOf(1, 0, "call-b")), eq(factsOf(0, 0, "call-a")));
    }

    /**
     * 策略点名按失败收尾的成员当场就出结果：这一条照失败落，动作真的落到它身上了。
     *
     * <p>与压住那两条不同，指定失败不需要成员进入等待：工具的真实成功结果会被改写成预置数据点名的
     * 失败，落库之后才算「动作生效」。</p>
     */
    @Test
    void aFailureRuleOnAnInPlaceMemberAppliesWhenTheMemberIsWritten() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"fail\":\"这个场景要造一条失败成员\"}]}",
                                objectMapper)
                        .orElseThrow();

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        assertThat(store.memberRows(groupId)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name());
        verify(ruleHits).recordAction(RUN_ID, 0, FixtureRuleHitStore.APPLIED_FAILURE,
                "成员按预置数据点名的原因收成失败");
    }

    /**
     * 预置数据 Run 上，分段执行器要把「这是哪一次调用」报给预置数据。
     *
     * <p>报的身份必须含这条 Run、计划代际、节点、第几次尝试、第几段、段内第几次模型回合：预置数据按身份
     * 发回复，身份报错或不报都会当场拒绝，不会换真实模型接着跑。</p>
     */
    @Test
    void aFixtureSegmentReportsItsCallIdentityToTheFixture() {
        FixtureCallStore calls = mock(FixtureCallStore.class);
        when(calls.claim(any(), any(), any(), any(), any()))
                .thenReturn(new FixtureCallStore.Claim(0, "身份", "声明", false, "摘要", OffsetDateTime.now()));
        ScriptedChatModel scripted = scriptedModel("""
                {"turns":[{"for":{"stage":"node","segmentSequence":0},"text":"这一段只说话"}]}
                """, calls);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                segment(segmentIdentity(0), startPayload(), List.of(), null, scripted));

        assertThat(outcome).isInstanceOf(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class);
        assertThat(((DualPoolWaitGroupNodeExecutor.Outcome.Completed) outcome)
                .resultPatch().get("output")).isEqualTo("这一段只说话");
        org.mockito.ArgumentCaptor<FixtureCallIdentity> reported =
                org.mockito.ArgumentCaptor.forClass(FixtureCallIdentity.class);
        org.mockito.Mockito.verify(calls).claim(org.mockito.ArgumentMatchers.eq(RUN_ID),
                org.mockito.ArgumentMatchers.eq("fx-1"), org.mockito.ArgumentMatchers.eq("scenario-a"),
                any(), reported.capture());
        assertThat(reported.getValue().describe()).isEqualTo(FixtureCallIdentity
                .nodeSegment(RUN_ID, GENERATION, NODE_ID, 0, 0, 0).describe());
    }

    /**
     * 两段的回复各归各段，与执行先后无关。
     *
     * <p>脚本给第 0 段与第 1 段各声明了一条回复；这里先跑第 1 段，它拿到的仍然是声明给第 1 段的那一份。
     * 换成「按第几次调用发回复」的做法，这里就会拿错。</p>
     */
    @Test
    void eachSegmentGetsTheReplyDeclaredForItWhateverOrderTheyRunIn() {
        FixtureCallStore calls = mock(FixtureCallStore.class);
        // 预置数据按身份派发：这里把身份里的分段序号映射到给它声明的那一个回合。
        when(calls.claim(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            FixtureCallIdentity identity = invocation.getArgument(4);
            int sequence = Integer.parseInt(identity.scope().get("segmentSequence"));
            return new FixtureCallStore.Claim(sequence, "第 " + sequence + " 段", "声明", false, "摘要",
                    OffsetDateTime.now());
        });
        ScriptedChatModel scripted = scriptedModel("""
                {"turns":[
                  {"for":{"stage":"node","segmentSequence":0},"text":"第 0 段的回复"},
                  {"for":{"stage":"node","segmentSequence":1},"text":"第 1 段的回复"}]}
                """, calls);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), null, scripted));

        assertThat(((DualPoolWaitGroupNodeExecutor.Outcome.Completed) outcome)
                .resultPatch().get("output")).isEqualTo("第 1 段的回复");
    }

    private ScriptedChatModel scriptedModel(String scriptJson, FixtureCallStore calls) {
        FrozenModelScript script = FrozenModelScript.parse("fx-1", scriptJson, objectMapper);
        // 这个替身里的预置数据内容不会变：每次调用前重读拿到的就是同一份，摘要与建对象时一致。
        return new ScriptedChatModel(RUN_ID, "fx-1", "scenario-a", script, calls,
                () -> new ScriptedChatModel.FixtureScript("fx-1", "scenario-a", script));
    }

    /** 一次调用在策略眼里的身份：与执行器凑出来的字段一致（计划代际、节点、尝试、段、模型回合、序号）。 */
    private static AcceptanceReleasePolicy.MemberFacts factsOf(int segmentSequence,
                                                              int memberSeq,
                                                              String toolCallId) {
        return new AcceptanceReleasePolicy.MemberFacts(GENERATION, NODE_ID, 0, segmentSequence, 0,
                memberSeq, toolCallId);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution firstSegment(
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy) {
        return segment(segmentIdentity(0), startPayload(), specifications, releasePolicy);
    }

    /** 执行模型直接给脚本模型的一段输入，不带放行策略会话。 */
    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(
            NodeWorkItemIdentity identity,
            JsonNode payload,
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy,
            ChatModel segmentModel) {
        return segmentExecution(identity, payload, request(segmentModel, null, specifications));
    }

    /** 带这条 Run 放行策略的一段输入：策略包成验收会话，规则命中与动作登记写到 {@link #ruleHits}。 */
    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(
            NodeWorkItemIdentity identity,
            JsonNode payload,
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy) {
        return segmentExecution(identity, payload, request(
                world.willfrog.agentlangchain.support.LangchainTestFixtures.archivedNodeModel(model),
                new AcceptanceRunReleasePolicy(RUN_ID, releasePolicy, store, null, ruleHits),
                specifications));
    }
}
