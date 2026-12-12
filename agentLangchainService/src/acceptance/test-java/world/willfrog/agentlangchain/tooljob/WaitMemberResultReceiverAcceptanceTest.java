package world.willfrog.agentlangchain.tooljob;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agentlangchain.acceptance.AcceptanceFixtureExecutionException;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePointStore;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicy;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicyExtension;
import world.willfrog.agentlangchain.acceptance.AcceptanceRunPolicyRegistry;
import world.willfrog.agentlangchain.acceptance.FixtureRuleHitStore;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 结果接收方上依赖真实放行策略的用例，只在验收构建（打开 {@code beta-acceptance}）里编译与执行。
 *
 * <p>这些用例原来与默认测试同在一个类里；验收类迁出生产源码后，默认构建里不再有它们用到的类，
 * 所以整段迁到这里。用例正文与迁出前逐字相同，替身与造数方法来自
 * {@link WaitMemberResultReceiverTestSupport}。</p>
 */
class WaitMemberResultReceiverAcceptanceTest extends WaitMemberResultReceiverTestSupport {

    /** 放行策略读法、放行点与命中登记的替身：验收会话经它们读策略、查放行点、登记命中，用例在这里核对。 */
    private final AcceptanceRunPolicyRegistry acceptancePolicies = Mockito.mock(AcceptanceRunPolicyRegistry.class);
    private final AcceptanceReleasePointStore releasePoints = Mockito.mock(AcceptanceReleasePointStore.class);
    private final FixtureRuleHitStore ruleHits = Mockito.mock(FixtureRuleHitStore.class);

    /** 验收构建里结果接收方通过放行策略扩展取每条 Run 的会话；默认构建里没有这一步。 */
    @BeforeEach
    void installReleasePolicyExtension() {
        ReflectionTestUtils.setField(receiver, "releasePolicyExtension",
                new AcceptanceReleasePolicyExtension(acceptancePolicies, waitGroupStore, releasePoints, ruleHits));
    }

    /** 预置数据点名要等放行点：这一轮连沙箱都不去问，只把下次查询时间推一小步。 */
    @Test
    void aMemberHeldByAReleasePointIsNotCollectedYet() {
        givenGroupMembers(givenDueMember());
        policyOf(holdRule());
        when(releasePoints.isOpened(RUN_ID, "point-a")).thenReturn(false);
        Mockito.lenient().when(waitGroupStore.holdMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), any()))
                .thenReturn(true);
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");

        assertThat(receiver.round()).isEqualTo(1);

        assertThat(capturedHeldNextPoll()).as("压住要推下次查询时间，而且推到将来").isAfter(OffsetDateTime.now());
        verify(sandboxService, never()).getTaskStatus(any(GetTaskStatusRequest.class));
        verify(waitGroupStore, never()).completeMember(any());
        verify(waitGroupStore, never()).rescheduleMember(anyLong(), anyString(), any(), anyInt());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverHoldPushesTotal", 1L)
                .containsEntry("waitMemberReceiverHeldNow", 1)
                .containsEntry("waitMemberReceiverDeferredTotal", 0L);
    }

    /** 放行点被控制面标成已放行之后，这条成员照常收尾；已经不再压它。 */
    @Test
    void aHeldMemberIsCollectedOnceItsReleasePointOpens() {
        givenGroupMembers(givenDueMember());
        policyOf(holdRule());
        when(releasePoints.isOpened(RUN_ID, "point-a")).thenReturn(true);
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        verify(waitGroupStore, never()).holdMember(anyLong(), anyString(), any());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverCompletedTotal", 1L)
                .containsEntry("waitMemberReceiverHoldPushesTotal", 0L);
    }

    /** 等兄弟成员先落终态：名单里还有没落的就先压住，全落了就照常接结果。 */
    @Test
    void aMemberWaitingForItsPeersHoldsUntilTheyAllFinish() {
        givenDueMember();
        policyOf(peerRule("tc-2"));
        WaitMember due = givenDueMember();
        WaitMember peer = peerMember(1, "tc-2");
        peer.setState(WaitMemberState.RUNNING.name());
        givenGroupMembers(due, peer);
        Mockito.lenient().when(waitGroupStore.holdMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), any()))
                .thenReturn(true);

        assertThat(receiver.round()).isEqualTo(1);
        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverHoldPushesTotal", 1L);

        // 兄弟成员落了终态：这一轮不再压，照常把结果接回来。
        peer.setState(WaitMemberState.SUCCEEDED.name());
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        assertThat(receiver.round()).isEqualTo(1);
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
    }

    /** 预置数据点名按失败收尾：沙箱明明成功，成员也落失败，原因写清是这个场景点名的。 */
    @Test
    void aDesignatedMemberFailsEvenWhenTheSandboxSucceeded() {
        givenGroupMembers(givenDueMember());
        policyOf("{\"rules\":[{\"for\":{\"planGeneration\":2,\"nodeId\":\"node-1\",\"nodeAttempt\":1,\"segmentSequence\":3,\"modelTurn\":0,\"memberSeq\":0},"
                + "\"fail\":\"这个场景要造一条失败成员\"}]}");
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        MemberCompletionRequest request = capturedRequest();
        assertThat(request.memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(request.resultRefJson())
                .as("结论是失败，但拿回来的东西不丢：" + request.resultRefJson())
                .contains("acceptance_fixture_designated_failure")
                .contains("这个场景要造一条失败成员")
                .contains("done");
        // 名额与用量照常收尾：被点名按失败收尾不等于这次调用没发生过。
        verify(settlement).settleResolved(any(), any(), any(), any(), any(), any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverDesignatedFailuresTotal", 1L);
    }

    /**
     * 策略点了这个等待组里没有的成员：预置数据写错了，成员按失败收尾，不许压住干等。
     *
     * <p>这条收尾还得走正常那条路：先把沙箱的真实终态取回来、按真实终态把名额与用量结算掉，再落失败。
     * 已经派发的成员名额挂在沙箱任务上，绕开真实终态去收尾（当成「作业从来没建出来」）会让名额永远
     * 还不回去，这条成员也就永远停在这里。</p>
     */
    @Test
    void aPolicyPointingAtAnUnknownPeerFailsTheMemberAfterRealSettlement() {
        givenGroupMembers(givenDueMember());
        policyOf(peerRule("tc-missing"));
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        assertThat(capturedRequest().resultRefJson())
                .contains("acceptance_fixture_policy_peer_unknown")
                .contains("tc-missing");
        ArgumentCaptor<String> settledStatus = ArgumentCaptor.forClass(String.class);
        verify(settlement).settleResolved(any(), any(), settledStatus.capture(), any(), any(), any());
        assertThat(settledStatus.getValue())
                .as("按沙箱自己的终态结算，名额与用量照实记")
                .isEqualTo("SUCCEEDED");
        verify(sandboxService).getTaskStatus(any(GetTaskStatusRequest.class));
        verify(waitGroupStore, never()).holdMember(anyLong(), anyString(), any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverPolicyRefusalsTotal", 1L);
    }

    /**
     * 策略这一侧读不出来：这条成员按失败收尾，原因写清是预置数据这一侧的问题，不推后重试。
     *
     * <p>照样先问沙箱、再结算：这条成员的外部作业可能真的在跑、真的占着名额，先结算再落失败，
     * 账才收得回来。</p>
     */
    @Test
    void anUnreadablePolicyFailsTheMemberInsteadOfRetryingForever() {
        givenDueMember();
        Mockito.lenient().when(acceptancePolicies.policyForRun(any()))
                .thenThrow(AcceptanceFixtureExecutionException.refuse("acceptance_fixture_identity_changed",
                        "这条 Run 的预置数据身份中途换了"));
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        assertThat(capturedRequest().resultRefJson())
                .contains("acceptance_fixture_policy_unreadable")
                .contains("acceptance_fixture_identity_changed");
        verify(settlement).settleResolved(any(), any(), eq("SUCCEEDED"), any(), any(), any());
        verify(waitGroupStore, never()).rescheduleMember(anyLong(), anyString(), any(), anyInt());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverCompletedTotal", 1L)
                .containsEntry("waitMemberReceiverDeferredTotal", 0L);
    }

    /** 读数按真的落库成功记：收尾没成、下一轮还要重来一次的那次，不算发生过一次。 */
    @Test
    void aRefusalIsCountedOnlyAfterItIsWritten() {
        givenGroupMembers(givenDueMember());
        policyOf(peerRule("tc-missing"));
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        when(settlement.settleResolved(any(), any(), any(), any(), any(), any()))
                .thenReturn(new WaitMemberSettlement.Outcome(false, "reservation_busy"));

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot())
                .as("这一轮没写进库里，不算发生过一次")
                .containsEntry("waitMemberReceiverPolicyRefusalsTotal", 0L)
                .containsEntry("waitMemberReceiverDeferredTotal", 1L);

        when(settlement.settleResolved(any(), any(), any(), any(), any(), any()))
                .thenReturn(new WaitMemberSettlement.Outcome(true, null));
        completion(true, WaitMemberState.FAILED, null);
        receiver.round();

        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverPolicyRefusalsTotal", 1L);
    }

    /**
     * 等兄弟成员这条规则也吃超时放行时限：兄弟一直不落终态，压过时限就照常收尾。
     *
     * <p>没有这条超时保护，预置数据写出一条等不出头的等待关系（比如等一个已经取消、再也不会有人碰的成员）
     * 会把这条成员永远压在那里。</p>
     */
    @Test
    void aMemberWaitingForItsPeersIsReleasedWhenTheHoldTimesOut() throws Exception {
        givenDueMember();
        policyOf(peerRuleWithHoldTimeout());
        WaitMember due = givenDueMember();
        WaitMember peer = peerMember(1, "tc-2");
        peer.setState(WaitMemberState.RUNNING.name());
        givenGroupMembers(due, peer);
        Mockito.lenient().when(waitGroupStore.holdMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), any()))
                .thenReturn(true);
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        assertThat(receiver.round()).isEqualTo(1);
        verify(waitGroupStore, never()).completeMember(any());

        Thread.sleep(1100L);
        assertThat(receiver.round()).isEqualTo(1);

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverReleasedOnHoldTimeoutTotal", 1L);
    }

    /** 兄弟成员已经取消：它不会再变，等待到这里就结束，不把它当成还在跑。 */
    @Test
    void aCanceledPeerCountsAsFinished() {
        givenDueMember();
        policyOf(peerRule("tc-2"));
        WaitMember due = givenDueMember();
        WaitMember peer = peerMember(1, "tc-2");
        peer.setState(WaitMemberState.CANCELED.name());
        givenGroupMembers(due, peer);
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        verify(waitGroupStore, never()).holdMember(anyLong(), anyString(), any());
    }

    /** 压过超时放行时限还没人放行：照常收尾，读数里单独记一笔，别把「没人放行」当成「被放行」。 */
    @Test
    void aMemberHeldTooLongIsReleased() throws Exception {
        givenGroupMembers(givenDueMember());
        policyOf(holdRuleWithHoldTimeout());
        when(releasePoints.isOpened(RUN_ID, "point-a")).thenReturn(false);
        Mockito.lenient().when(waitGroupStore.holdMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), any()))
                .thenReturn(true);
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        assertThat(receiver.round()).isEqualTo(1);
        verify(waitGroupStore, never()).completeMember(any());

        // 超时放行时限是秒级，这里只能真的等过去：压住的起点是上一轮第一次压住的那一刻。
        Thread.sleep(1100L);
        assertThat(receiver.round()).isEqualTo(1);

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverReleasedOnHoldTimeoutTotal", 1L)
                .containsEntry("waitMemberReceiverCompletedTotal", 1L);
    }

    /**
     * uniqueExternalTask 打中一个已经绑过别人的成员：照常接沙箱结果，不压住、不改写成验收失败。
     *
     * <p>这是场景 2 汇总节点再调一次 python 的路径。命中表只留第一行；后来这条是真实业务结果，
     * 仪器只记越界，不销毁数据。</p>
     */
    @Test
    void aUniqueOverHitProceedsWithTheSandboxResult() {
        givenGroupMembers(givenDueMember());
        policyOf("{\"rules\":[{\"match\":\"uniqueExternalTask\",\"toolName\":\"executePython\","
                + "\"holdUntilPoint\":\"point-a\"}]}");
        when(ruleHits.recordMatch(any(), any(), anyLong(), any()))
                .thenReturn(FixtureRuleHitStore.MatchBinding.ALREADY_BOUND_OTHER);
        FixtureRuleHitStore.RuleHit bound = new FixtureRuleHitStore.RuleHit(0, "holdUntilPoint",
                "uniqueExternalTask", 99L,
                new AcceptanceReleasePolicy.MemberFacts(2, "other-node", 0, 0, 0, 0, "call-first"),
                OffsetDateTime.now(), null, null, null);
        when(ruleHits.hitOf(eq(RUN_ID), eq(0))).thenReturn(Optional.of(bound));
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        assertThat(capturedRequest().resultRefJson())
                .doesNotContain("acceptance_fixture_policy_unreadable");
        verify(waitGroupStore, never()).holdMember(anyLong(), anyString(), any());
        verify(ruleHits).recordOverHit(eq(RUN_ID), any(), any(), any());
    }

    // ==================== 造数据 ====================

    /** 这个等待组里已落库的成员：结果接收方按它们算「选择器打中了哪一条」。 */
    private void givenGroupMembers(WaitMember... members) {
        Mockito.lenient().when(waitGroupStore.listMembers(GROUP_ID)).thenReturn(List.of(members));
    }

    /** 组里的另一条成员：序号与当前这条不同，工具调用编号按用例需要给。 */
    private static WaitMember peerMember(int memberSeq, String toolCallId) {
        WaitMember peer = member();
        peer.setMemberSeq(memberSeq);
        peer.setMemberIdentity("peer-member-" + memberSeq);
        peer.setToolCallId(toolCallId);
        return peer;
    }

    /** 点名压住这条成员：选择器写清是哪个节点的哪一条成员，不靠工具调用编号。 */
    private static String holdRule() {
        return "{\"rules\":[{\"for\":{\"planGeneration\":2,\"nodeId\":\"node-1\",\"nodeAttempt\":1,\"segmentSequence\":3,\"modelTurn\":0,\"memberSeq\":0},"
                + "\"holdUntilPoint\":\"point-a\"}]}";
    }

    private static String holdRuleWithHoldTimeout() {
        return "{\"maxHoldSeconds\":1,\"rules\":[{\"for\":{\"planGeneration\":2,\"nodeId\":\"node-1\",\"nodeAttempt\":1,\"segmentSequence\":3,\"modelTurn\":0,\"memberSeq\":0},"
                + "\"holdUntilPoint\":\"point-a\"}]}";
    }

    /** 点名等另一条成员先落终态：等谁也用选择器写，光写编号在别的组里会点错。 */
    private static String peerRule(String peerToolCallId) {
        return "{\"rules\":[{\"for\":{\"planGeneration\":2,\"nodeId\":\"node-1\",\"nodeAttempt\":1,\"segmentSequence\":3,\"modelTurn\":0,\"memberSeq\":0},"
                + "\"releaseAfter\":[{\"toolCallId\":\"" + peerToolCallId + "\"}]}]}";
    }

    private static String peerRuleWithHoldTimeout() {
        return "{\"maxHoldSeconds\":1,\"rules\":[{\"for\":{\"planGeneration\":2,\"nodeId\":\"node-1\",\"nodeAttempt\":1,\"segmentSequence\":3,\"modelTurn\":0,\"memberSeq\":0},"
                + "\"releaseAfter\":[{\"memberSeq\":1}]}]}";
    }

    /** 让这条 Run 拿到一份真的放行策略：策略读法与写进库里的那份 JSON 是同一套。 */
    private void policyOf(String policyJson) {
        Mockito.lenient().when(acceptancePolicies.policyForRun(any())).thenReturn(Optional.of(
                AcceptanceReleasePolicy.parse("fx-receiver", policyJson, objectMapper).orElseThrow()));
    }

    /** 压住这条成员时推给库里的下次查询时间。 */
    private OffsetDateTime capturedHeldNextPoll() {
        ArgumentCaptor<OffsetDateTime> nextPoll = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(waitGroupStore).holdMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), nextPoll.capture());
        return nextPoll.getValue();
    }
}
