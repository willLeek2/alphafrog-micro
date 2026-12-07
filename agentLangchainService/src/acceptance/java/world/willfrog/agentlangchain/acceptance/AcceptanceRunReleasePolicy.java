package world.willfrog.agentlangchain.acceptance;

import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agentlangchain.extension.ImmediateOutcome;
import world.willfrog.agentlangchain.extension.ReleaseBatch;
import world.willfrog.agentlangchain.extension.ReleaseDecision;
import world.willfrog.agentlangchain.extension.ReleaseMemberFacts;
import world.willfrog.agentlangchain.extension.ReleasePolicyUnavailableException;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验收构建里一条 Run 的放行策略会话。
 *
 * <p>这里放着原来散在结果接收方与节点执行器里的放行判断：派发之前核对这一批点名的成员做不做得到、
 * 结果接收方每一轮决定压住还是接结果、工具当场完成时是否改写成败，以及规则命中与动作结果的登记。
 * 判断用到的策略、命中记录与放行点都在验收这一侧；生产源码只通过中立接口问结论。</p>
 *
 * <p>进程内状态（压住计时、已经记过的命中）按 Run 走：进程重启会从零重新计时，持久事实全部在库里。
 * 压住计时从本进程第一次压住这条成员那一刻算起，超时保护是防止没人放行时整条链停在那里。</p>
 */
public class AcceptanceRunReleasePolicy implements RunReleasePolicy {

    /** 被点名按失败收尾的成员，结果体里写的错误码。 */
    static final String DESIGNATED_FAILURE_CODE = "acceptance_fixture_designated_failure";
    /** 点名的动作没有落到成员身上时，结果体里写的错误码。 */
    static final String RULE_ACTION_NOT_APPLIED_CODE = "acceptance_fixture_rule_action_not_applied";
    /** 策略点名的兄弟成员在这个等待组里对不上时，按失败收尾的错误码。 */
    static final String POLICY_PEER_UNKNOWN = "acceptance_fixture_policy_peer_unknown";

    /**
     * 被压住的成员，下一次查询时间往前推多少。
     *
     * <p>比一轮的轮询间隔长：压住的成员每一轮都会被扫到，推得太短会让一批被压住的成员把每一轮的
     * 扫描名额占满，同一批里别的 Run 的成员就排不上。推后这么久的代价是放行之后最多等这么久才被
     * 接回来，验收看得见、几秒钟的延迟可以接受。</p>
     */
    private static final long HOLD_POLL_DELAY_MS = 5000L;

    private final String runId;
    private final AcceptanceReleasePolicy policy;
    private final WaitGroupStore waitGroupStore;
    private final AcceptanceReleasePointStore releasePoints;
    private final FixtureRuleHitStore ruleHitStore;

    /** 这个进程已经往库里记过的命中（Run|规则|组|成员）：同一件事不必每一轮都去问一次库。 */
    private final Set<String> recordedRuleHits = ConcurrentHashMap.newKeySet();
    /** 越界命中的成员键：已经记过越界之后每一轮都要照常接结果，不能回头去压住。 */
    private final Set<String> overHitRuleMembers = ConcurrentHashMap.newKeySet();
    /** 被压住的成员从哪一刻起被压：超时放行按这个时刻算；不再被压、成员落终态、Run 进终态时清掉。 */
    private final Map<String, HeldSince> heldSinceByMember = new ConcurrentHashMap<>();

    public AcceptanceRunReleasePolicy(String runId,
                               AcceptanceReleasePolicy policy,
                               WaitGroupStore waitGroupStore,
                               AcceptanceReleasePointStore releasePoints,
                               FixtureRuleHitStore ruleHitStore) {
        this.runId = runId;
        this.policy = policy;
        this.waitGroupStore = waitGroupStore;
        this.releasePoints = releasePoints;
        this.ruleHitStore = ruleHitStore;
    }

    @Override
    public ReleaseBatch beginBatch(List<ReleaseMemberFacts> members) {
        List<AcceptanceReleasePolicy.MemberFacts> facts = toPolicyFacts(members);
        try {
            AcceptanceReleasePolicy.RuleMatches matches = policy.match(facts);
            policy.rejectCyclesInGroup(facts, matches);
            return new Batch(members, matches, unwaitableTargetReason(members, matches));
        } catch (AcceptanceFixtureExecutionException e) {
            throw unavailable(e);
        }
    }

    @Override
    public ReleaseDecision decideMember(ReleaseMemberFacts member, List<ReleaseMemberFacts> groupMembers) {
        String key = memberKey(member);
        List<AcceptanceReleasePolicy.MemberFacts> facts = toPolicyFacts(groupMembers);
        AcceptanceReleasePolicy.MemberFacts self = toPolicyFacts(member);
        try {
            Optional<AcceptanceReleasePolicy.Rule> matched =
                    policy.ruleAt(policy.match(facts), self);
            if (matched.isEmpty()) {
                matched = recordedHitRule(member);
            }
            if (matched.isEmpty()) {
                heldSinceByMember.remove(key);
                return ReleaseDecision.proceed(null, null);
            }
            AcceptanceReleasePolicy.Rule rule = matched.get();
            if (!recordRuleHit(member, rule)) {
                heldSinceByMember.remove(key);
                return ReleaseDecision.proceed(null, null);
            }
            List<AcceptanceReleasePolicy.MemberFacts> peers;
            try {
                peers = policy.peersOf(rule, self, facts);
            } catch (AcceptanceFixtureExecutionException e) {
                heldSinceByMember.remove(key);
                return ReleaseDecision.refuse(POLICY_PEER_UNKNOWN, e.getMessage());
            }
            List<String> waitingFor = new ArrayList<>();
            for (AcceptanceReleasePolicy.MemberFacts peer : peers) {
                ReleaseMemberFacts peerMember = memberOf(groupMembers, peer);
                if (peerMember != null && !peerMember.terminal()) {
                    // 「还会不会再变」与「算不算组的一次有效结束」是两个判据：这里问的是前者。
                    // 只看成功与失败会把已经取消、已经迟到的成员当成还在跑，那条等待就永远等不到头。
                    waitingFor.add(peer.describe());
                }
            }
            String releaseKey = rule.holdReleaseKey() == null ? "<无>" : rule.holdReleaseKey();
            boolean waitingForPeers = !waitingFor.isEmpty();
            boolean waitingForPoint = false;
            if (!waitingForPeers && rule.holds()) {
                waitingForPoint = !releasePoints.isOpened(runId, rule.holdReleaseKey());
            }
            if (waitingForPeers || waitingForPoint) {
                if (heldTooLong(member)) {
                    // 超时保护：压过时限还没人放行就照常接结果，读数里单独记一笔，别把「没人放行」当成「被放行」。
                    heldSinceByMember.remove(key);
                    return ReleaseDecision.releasedOnHoldTimeout();
                }
                String reason = waitingForPeers
                        ? "waiting_for:" + String.join(",", waitingFor)
                        : "waiting_release_point:" + releaseKey;
                return hold(member, rule, waitingForPeers
                        ? FixtureRuleHitStore.APPLIED_PEER : FixtureRuleHitStore.APPLIED_HOLD, reason);
            }
            heldSinceByMember.remove(key);
            return ReleaseDecision.proceed(
                    rule.fails() ? DESIGNATED_FAILURE_CODE : null,
                    rule.fails() ? rule.failureDetail() : null);
        } catch (AcceptanceFixtureExecutionException e) {
            throw unavailable(e);
        }
    }

    @Override
    public void recordDesignatedFailureApplied(ReleaseMemberFacts member,
                                               List<ReleaseMemberFacts> groupMembers) {
        ruleFor(member, groupMembers).filter(AcceptanceReleasePolicy.Rule::fails).ifPresent(rule ->
                ruleHitStore.recordAction(runId, rule.index(), FixtureRuleHitStore.APPLIED_FAILURE,
                        "按失败收尾：" + rule.failureDetail()));
    }

    @Override
    public boolean releasePointOpened(String releaseKey) {
        return releasePoints.isOpened(runId, releaseKey);
    }

    @Override
    public void forgetMember(long groupId, String memberIdentity) {
        heldSinceByMember.remove(groupId + "|" + memberIdentity);
    }

    @Override
    public int heldCount() {
        return heldSinceByMember.size();
    }

    /** 这条 Run 走到终态：放掉进程内状态。持久记录留给验收执行器读。 */
    void evict() {
        heldSinceByMember.clear();
        recordedRuleHits.clear();
        overHitRuleMembers.clear();
    }

    /**
     * 这一批在派发之前核对：点名的动作在这一批里做不做得到。
     *
     * <p>「压住等放行点」与「等兄弟成员先落终态」这两种动作，前提是这条成员的结果以后才回来。
     * 点名的成员如果是一个当场就出结果的工具，这两种动作没有可等的东西，系统只能把它照原样收成
     * 终态；那时命中的那一行已经在库里，终态核对会以为「压住过」「等过」，一次本来没跑出目标控制流
     * 的验收会显示证据完整。所以这一类配置在派发之前就拒绝。</p>
     *
     * @return 空表示这一批做得到；有值时是拒绝的原因
     */
    private String unwaitableTargetReason(List<ReleaseMemberFacts> members,
                                          AcceptanceReleasePolicy.RuleMatches matches) {
        for (AcceptanceReleasePolicy.Rule rule : policy.rules()) {
            for (AcceptanceReleasePolicy.MemberFacts target : matches.targetsOf(rule.index())) {
                if (!rule.holds() && !rule.waitsForPeers()) {
                    continue;
                }
                ReleaseMemberFacts member = memberOf(members, target);
                if (member == null || member.waitsInBackground()) {
                    // 会转后台的工具结果以后才回来，压住与等兄弟成员都有可等的东西。
                    continue;
                }
                // 内联调用没有等待成员：压住与等兄弟成员没有可等的对象，配置在派发前就停下。
                return "acceptance_fixture_rule_needs_waiting_member:" + rule.index() + ":" + target.toolName();
            }
        }
        return null;
    }

    /**
     * 这一批里规则打中了谁，登记到等待组上。
     *
     * <p>规则只写「点名某一次调用」时，字段名或序号写错不会报错，只会一条成员都打不中。所以命中要
     * 落库，跑到终态时按它核对。{@code uniqueExternalTask} 打中一个已经绑过别人的目标时，这一条从
     * 返回的命中里拿掉：后面不会再按这条规则改写它的业务结果。越界记在已经绑定的那一行上。
     * {@code allExternalTasks} 的其余成员仍留在命中里，动作按内存生效。</p>
     */
    private AcceptanceReleasePolicy.RuleMatches recordPolicyMatches(
            long groupId,
            AcceptanceReleasePolicy.RuleMatches matches) {
        if (matches == null) {
            return null;
        }
        Map<Integer, List<AcceptanceReleasePolicy.MemberFacts>> kept = new LinkedHashMap<>();
        for (AcceptanceReleasePolicy.Rule rule : policy.rules()) {
            List<AcceptanceReleasePolicy.MemberFacts> keptTargets = new ArrayList<>();
            for (AcceptanceReleasePolicy.MemberFacts target : matches.targetsOf(rule.index())) {
                FixtureRuleHitStore.MatchBinding binding =
                        ruleHitStore.recordMatch(runId, rule, groupId, target);
                if (binding == FixtureRuleHitStore.MatchBinding.ALREADY_BOUND_OTHER) {
                    if (AcceptanceReleasePolicy.MATCH_ALL_EXTERNAL_TASKS.equals(rule.match())) {
                        // 命中表按规则序号只留第一行；其余成员的压住仍按内存里的命中生效。
                        keptTargets.add(target);
                        continue;
                    }
                    AcceptanceReleasePolicy.MemberFacts bound = ruleHitStore.hitOf(runId, rule.index())
                            .map(FixtureRuleHitStore.RuleHit::target)
                            .orElse(null);
                    ruleHitStore.recordOverHit(runId, rule, target, bound);
                    continue;
                }
                keptTargets.add(target);
            }
            if (!keptTargets.isEmpty()) {
                kept.put(rule.index(), keptTargets);
            }
        }
        return new AcceptanceReleasePolicy.RuleMatches(kept);
    }

    /** 这条成员身上的规则（按选择器匹配，一个等待组里一条成员最多被一条规则点名）。 */
    private Optional<AcceptanceReleasePolicy.Rule> ruleFor(ReleaseMemberFacts member,
                                                           List<ReleaseMemberFacts> members) {
        Optional<AcceptanceReleasePolicy.Rule> matched =
                policy.ruleAt(policy.match(toPolicyFacts(members)), toPolicyFacts(member));
        if (matched.isPresent()) {
            return matched;
        }
        return recordedHitRule(member);
    }

    /**
     * 派发时已经按 {@code uniqueExternalTask} 绑过的命中：结果接收方没有参数正文，按命中行找回。
     */
    private Optional<AcceptanceReleasePolicy.Rule> recordedHitRule(ReleaseMemberFacts member) {
        List<FixtureRuleHitStore.RuleHit> hits = ruleHitStore.hitsOf(runId);
        if (hits == null || hits.isEmpty()) {
            return Optional.empty();
        }
        for (FixtureRuleHitStore.RuleHit hit : hits) {
            if (hit.groupId() != member.groupId()) {
                continue;
            }
            if (hit.target() == null || hit.target().memberSeq() != member.memberSeq()) {
                continue;
            }
            for (AcceptanceReleasePolicy.Rule rule : policy.rules()) {
                if (rule.index() == hit.ruleIndex()) {
                    return Optional.of(rule);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 记一笔「这条规则真的打中了这条成员」。
     *
     * <p>同一件事只往库里记一次：这条成员被压住时会一轮一轮地走到这里，每一轮都写一遍没有意义。
     * 记失败时不留下「已经记过」的记号，下一轮再试。返回 false 表示这条规则已经绑了别人：
     * {@code uniqueExternalTask} 越界命中，调用方应照常接结果，不要压住也不要改写成失败。
     * {@code allExternalTasks} 的其余成员返回 true，动作仍按内存命中生效。</p>
     */
    private boolean recordRuleHit(ReleaseMemberFacts member, AcceptanceReleasePolicy.Rule rule) {
        String key = runId + "|" + rule.index() + "|" + member.groupId() + "|" + member.memberSeq();
        if (overHitRuleMembers.contains(key)) {
            return false;
        }
        if (!recordedRuleHits.add(key)) {
            return true;
        }
        try {
            FixtureRuleHitStore.MatchBinding binding = ruleHitStore.recordMatch(runId, rule,
                    member.groupId(), toPolicyFacts(member));
            if (binding == FixtureRuleHitStore.MatchBinding.ALREADY_BOUND_OTHER) {
                if (AcceptanceReleasePolicy.MATCH_ALL_EXTERNAL_TASKS.equals(rule.match())) {
                    return true;
                }
                AcceptanceReleasePolicy.MemberFacts bound = ruleHitStore.hitOf(runId, rule.index())
                        .map(FixtureRuleHitStore.RuleHit::target)
                        .orElse(null);
                ruleHitStore.recordOverHit(runId, rule, toPolicyFacts(member), bound);
                overHitRuleMembers.add(key);
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            recordedRuleHits.remove(key);
            throw e;
        }
    }

    /**
     * 压住这条成员：只推下次查询时间，不动退避计数。
     *
     * <p>推后成功这一刻才算「点名的动作落到了这条成员身上」，所以证据也在这一刻写：成员已经不是
     * 执行中时这条语句一行都不改，那次不算压住，动作结果也就不会记成生效。</p>
     */
    private ReleaseDecision hold(ReleaseMemberFacts member,
                                 AcceptanceReleasePolicy.Rule rule,
                                 String appliedKind,
                                 String reason) {
        heldSinceByMember.putIfAbsent(memberKey(member),
                new HeldSince(runId, OffsetDateTime.now()));
        boolean pushed = waitGroupStore.holdMember(member.groupId(), member.memberIdentity(),
                OffsetDateTime.now().plus(Duration.ofMillis(HOLD_POLL_DELAY_MS)));
        if (pushed) {
            ruleHitStore.recordAction(runId, rule.index(), appliedKind, reason);
        }
        return ReleaseDecision.hold(pushed);
    }

    /**
     * 压住的时间超过策略给的超时放行时限了吗；策略没写超时限制就一直压着。
     *
     * <p>计时从本进程第一次压住这条成员那一刻算起，压在库里的只有「下次查询时间」——进程重启会从零
     * 重新计时。预置数据的压住是一场验收里的短时行为，超时保护是防止没人放行时整条链停在那里。</p>
     */
    private boolean heldTooLong(ReleaseMemberFacts member) {
        if (policy.maxHoldSeconds() <= 0) {
            return false;
        }
        HeldSince held = heldSinceByMember.computeIfAbsent(memberKey(member),
                key -> new HeldSince(runId, OffsetDateTime.now()));
        return held.since().plusSeconds(policy.maxHoldSeconds()).isBefore(OffsetDateTime.now());
    }

    private static String memberKey(ReleaseMemberFacts member) {
        return member.groupId() + "|" + member.memberIdentity();
    }

    private static ReleaseMemberFacts memberOf(List<ReleaseMemberFacts> members,
                                               AcceptanceReleasePolicy.MemberFacts facts) {
        for (ReleaseMemberFacts member : members) {
            if (toPolicyFacts(member).equals(facts)) {
                return member;
            }
        }
        return null;
    }

    private static List<AcceptanceReleasePolicy.MemberFacts> toPolicyFacts(List<ReleaseMemberFacts> members) {
        List<AcceptanceReleasePolicy.MemberFacts> facts = new ArrayList<>(members.size());
        for (ReleaseMemberFacts member : members) {
            facts.add(toPolicyFacts(member));
        }
        return List.copyOf(facts);
    }

    private static AcceptanceReleasePolicy.MemberFacts toPolicyFacts(ReleaseMemberFacts member) {
        return new AcceptanceReleasePolicy.MemberFacts(member.planGeneration(), member.nodeId(),
                member.nodeAttempt(), member.segmentSequence(), member.modelTurn(),
                member.memberSeq(), member.toolCallId(), member.externalOperationId(),
                member.toolName(), member.argumentText());
    }

    private static ReleasePolicyUnavailableException unavailable(AcceptanceFixtureExecutionException e) {
        return new ReleasePolicyUnavailableException(e.getMessage(), e);
    }

    /** 一条被压住的成员：属于哪条 Run、从哪一刻起被压。 */
    private record HeldSince(String runId, OffsetDateTime since) {
    }

    /** 一个模型回合里这一批工具调用的批次。 */
    private final class Batch implements ReleaseBatch {

        private final List<ReleaseMemberFacts> members;
        private final String rejectionReason;
        private AcceptanceReleasePolicy.RuleMatches matches;

        private Batch(List<ReleaseMemberFacts> members,
                      AcceptanceReleasePolicy.RuleMatches matches,
                      String rejectionReason) {
            this.members = List.copyOf(members);
            this.matches = matches;
            this.rejectionReason = rejectionReason;
        }

        @Override
        public String rejectionReason() {
            return rejectionReason;
        }

        @Override
        public void attachGroup(long groupId) {
            this.matches = recordPolicyMatches(groupId, matches);
        }

        @Override
        public ImmediateOutcome immediateOutcome(ReleaseMemberFacts member) {
            if (matches == null) {
                return ImmediateOutcome.none();
            }
            return policy.ruleAt(matches, toPolicyFacts(member))
                    .map(rule -> {
                        if (rule.fails()) {
                            return new ImmediateOutcome(DESIGNATED_FAILURE_CODE,
                                    rule.failureDetail(), null, null);
                        }
                        String detail = "放行策略 " + rule.describe() + " 点名的这条成员没有进入等待"
                                + "（当场出结果，或者已经按失败中止），压住与等兄弟成员没有可等的东西";
                        return new ImmediateOutcome(null, null, RULE_ACTION_NOT_APPLIED_CODE, detail);
                    })
                    .orElseGet(ImmediateOutcome::none);
        }

        @Override
        public void recordImmediateApplied(ReleaseMemberFacts member, ImmediateOutcome outcome) {
            if (matches == null || outcome == null) {
                return;
            }
            policy.ruleAt(matches, toPolicyFacts(member)).ifPresent(rule -> {
                if (outcome.designatedFailure()) {
                    ruleHitStore.recordAction(runId, rule.index(), FixtureRuleHitStore.APPLIED_FAILURE,
                            "成员按预置数据点名的原因收成失败");
                } else if (outcome.actionNotApplied()) {
                    ruleHitStore.recordAction(runId, rule.index(), FixtureRuleHitStore.NOT_APPLIED,
                            "这条成员（" + member.memberIdentity() + "，组内第 " + member.memberSeq()
                                    + " 条）没有进入等待，压住与等兄弟成员没有可等的东西");
                }
            });
        }
    }
}
