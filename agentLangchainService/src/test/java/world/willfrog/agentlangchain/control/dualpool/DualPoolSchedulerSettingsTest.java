package world.willfrog.agentlangchain.control.dualpool;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 调度参数的取值顺序、来源与读数。
 *
 * <p>量四件事：热配置优先于环境属性、环境属性优先于代码默认；不合法或互相矛盾的值被跳过并在读数里
 * 留下原因（而不是静默变成别的数）；每个值的来源与「改了要不要重启」都读得出来；读数覆盖全部双池参数
 * ——最后这一条按源码里出现的属性名逐条核对，漏一个就会失败。</p>
 */
class DualPoolSchedulerSettingsTest {

    private static final String PER_TURN = "agent.langchain.dual-pool.per-turn-new-node-limit";
    private static final String HIGH = "agent.langchain.dual-pool.global-unfinished-high-watermark";
    private static final String LOW = "agent.langchain.dual-pool.global-unfinished-low-watermark";
    private static final String VERSION = "agent.langchain.dual-pool.new-run-scheduler-version";

    /** 热配置优先：同一项在三层里都有，取热配置那一份。 */
    @Test
    void theHotConfigWinsOverTheEnvironmentProperty() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setPerTurnNewNodeLimit(3);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler,
                PER_TURN, "5", "agent.langchain.dual-pool.global-unfinished-high-watermark", "7");

        DualPoolSchedulerSettings.Setting setting = settings.perTurnNewNodeLimit();

        assertThat(setting.intValue()).isEqualTo(3);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_HOT_CONFIG);
        assertThat(setting.hotChangeable()).isTrue();
        assertThat(setting.rejection()).isNull();
    }

    /** 热配置没写这一项：用环境属性那层。 */
    @Test
    void anAbsentHotValueFallsBackToTheEnvironmentProperty() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(new AgentLlmProperties.Scheduler(),
                PER_TURN, "5");

        DualPoolSchedulerSettings.Setting setting = settings.perTurnNewNodeLimit();

        assertThat(setting.intValue()).isEqualTo(5);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
    }

    /** 两层都没有：用代码默认。 */
    @Test
    void withoutAnyConfigurationTheCodeDefaultIsUsed() {
        DualPoolSchedulerSettings.Setting setting = TestSchedulerSettings.propertyOnly().perTurnNewNodeLimit();

        assertThat(setting.intValue()).isEqualTo(8);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
    }

    /** 热配置给的值不合法：跳过它、用下一层，并把原因留在读数里。 */
    @Test
    void anInvalidHotValueIsSkippedWithAReason() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setPerTurnNewNodeLimit(0);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler, PER_TURN, "5");

        DualPoolSchedulerSettings.Setting setting = settings.perTurnNewNodeLimit();

        assertThat(setting.intValue()).as("不能用那个 0，也不能把它悄悄改成 1").isEqualTo(5);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(setting.rejection()).contains("不合法");
    }

    /** 热配置那一对不成立（低水位高于高水位）：整对跳到下一层，高水位不留在热配置那一层。 */
    @Test
    void aHotPairThatDoesNotHoldIsSkippedAsAWhole() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(100);
        scheduler.setGlobalUnfinishedLowWatermark(150);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler,
                HIGH, "128", LOW, "96");

        DualPoolSchedulerSettings.Setting low = settings.globalUnfinishedLowWatermark();
        DualPoolSchedulerSettings.Setting high = settings.globalUnfinishedHighWatermark();

        assertThat(high.intValue()).as("热配置那一对不成立：高水位也一起用环境属性那一层")
                .isEqualTo(128);
        assertThat(high.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(low.intValue()).isEqualTo(96);
        assertThat(low.source()).as("来源是真正给出这两个数的那一层，不是被跳过的那一层")
                .isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(low.rejection()).contains("热配置").contains("不成立");
    }

    /** 环境属性只写低水位时，与代码默认高水位跨层配对后采用。 */
    @Test
    void aLevelThatWritesOnlyOneWatermarkPairsWithTheNextLayer() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(40);
        scheduler.setGlobalUnfinishedLowWatermark(150);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler, LOW, "90");

        DualPoolSchedulerSettings.Setting low = settings.globalUnfinishedLowWatermark();
        DualPoolSchedulerSettings.Setting high = settings.globalUnfinishedHighWatermark();

        assertThat(high.intValue()).as("环境属性只写低水位 90 时，高水位与代码默认 128 配对").isEqualTo(128);
        assertThat(low.intValue()).isEqualTo(90);
        assertThat(high.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(low.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(high.rejection()).as("为什么没用热配置写的高水位 40，读数里要说得出")
                .contains("热配置").contains("不成立");
    }

    /** 业务名额走热配置，读数标明可以在运行期改。 */
    @Test
    void businessAdmissionLimitIsHotChangeable() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setBusinessAdmissionLimit(4);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler,
                DualPoolSchedulerSettings.KEY_BUSINESS_ADMISSION_LIMIT, "100");

        DualPoolSchedulerSettings.Setting setting = settings.snapshot()
                .get(DualPoolSchedulerSettings.KEY_BUSINESS_ADMISSION_LIMIT);

        assertThat(setting.intValue()).isEqualTo(4);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_HOT_CONFIG);
        assertThat(setting.hotChangeable()).isTrue();
    }

    /** 低水位与高水位相等是成立的组合：含义是「降到高水位才恢复」。 */
    @Test
    void aLowWatermarkEqualToTheHighOneIsAValidCombination() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(100);
        scheduler.setGlobalUnfinishedLowWatermark(100);

        DualPoolSchedulerSettings.Setting low = TestSchedulerSettings.hot(scheduler)
                .globalUnfinishedLowWatermark();

        assertThat(low.intValue()).isEqualTo(100);
        assertThat(low.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_HOT_CONFIG);
        assertThat(low.rejection()).isNull();
    }

    /** 两个水位都写 −1：表示不限，整对采用，不翻成 0 的「一直暂停」。 */
    @Test
    void bothWatermarksMinusOneMeanUnlimited() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(-1);
        scheduler.setGlobalUnfinishedLowWatermark(-1);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler, HIGH, "128", LOW, "96");

        DualPoolSchedulerSettings.Setting high = settings.globalUnfinishedHighWatermark();
        DualPoolSchedulerSettings.Setting low = settings.globalUnfinishedLowWatermark();

        assertThat(high.intValue()).isEqualTo(-1);
        assertThat(low.intValue()).isEqualTo(-1);
        assertThat(high.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_HOT_CONFIG);
        assertThat(low.rejection()).isNull();
    }

    /** 只写一个 −1：整对按配置错误处理，回落下一层并写清原因。 */
    @Test
    void aSingleMinusOneIsAConfigurationErrorNotUnlimited() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(-1);
        scheduler.setGlobalUnfinishedLowWatermark(96);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler, HIGH, "128", LOW, "96");

        DualPoolSchedulerSettings.Setting high = settings.globalUnfinishedHighWatermark();
        DualPoolSchedulerSettings.Setting low = settings.globalUnfinishedLowWatermark();

        assertThat(high.intValue()).as("只写一个 −1 不能触发不限").isEqualTo(128);
        assertThat(low.intValue()).isEqualTo(96);
        assertThat(high.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(high.rejection()).contains("热配置").contains("不成立");
    }

    /** 写 −2：值本身不合法，整对跳过并回落下一层。 */
    @Test
    void aValueBelowMinusOneIsRejected() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setGlobalUnfinishedHighWatermark(-2);
        scheduler.setGlobalUnfinishedLowWatermark(-2);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler, HIGH, "128", LOW, "96");

        assertThat(settings.globalUnfinishedHighWatermark().intValue()).isEqualTo(128);
        assertThat(settings.globalUnfinishedHighWatermark().source())
                .isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(settings.globalUnfinishedHighWatermark().rejection())
                .contains("热配置").contains("不合法");
    }

    /** 热配置里的退避上限小于初值：整对跳过，用下一层那一对，并把原因写清楚。 */
    @Test
    void aHotBackoffPairThatDoesNotHoldIsSkippedAsAWhole() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setRecoveryBackoffBaseMs(2000L);
        scheduler.setRecoveryBackoffMaxMs(500L);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler);

        DualPoolSchedulerSettings.Setting base = settings.recoveryBackoffBaseMs();
        DualPoolSchedulerSettings.Setting ceiling = settings.recoveryBackoffMaxMs();

        assertThat(base.longValue()).as("热配置那一对不成立，初值也用代码默认那一对").isEqualTo(500L);
        assertThat(ceiling.longValue()).isEqualTo(5000L);
        assertThat(ceiling.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(ceiling.rejection()).contains("热配置").contains("不成立");
    }

    /**
     * 报告里给的那种拼法：热配置写 9000/8000（这一对不成立），环境属性写 1000/2000（成立）。
     *
     * <p>整对按层回退的结果是环境属性那一对，而不是「热配置的 9000 配上环境属性的 9000」这种谁都没
     * 配过的组合。</p>
     */
    @Test
    void aValidPairOnTheNextLevelWinsAsAWholeOverAnInvalidPairAbove() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setRecoveryBackoffBaseMs(9000L);
        scheduler.setRecoveryBackoffMaxMs(8000L);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler,
                "agent.langchain.dual-pool.recovery.backoff-base-ms", "1000",
                "agent.langchain.dual-pool.recovery.backoff-max-ms", "2000");

        DualPoolSchedulerSettings.Setting base = settings.recoveryBackoffBaseMs();
        DualPoolSchedulerSettings.Setting ceiling = settings.recoveryBackoffMaxMs();

        assertThat(base.longValue()).isEqualTo(1000L);
        assertThat(ceiling.longValue()).isEqualTo(2000L);
        assertThat(base.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(ceiling.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(ceiling.rejection()).contains("热配置");
    }

    /** 热配置只写了初值、没写上限：整对跳过，不拿热配置的初值去配代码默认的上限。 */
    @Test
    void aHotLevelWithOnlyOneOfTheBackoffPairIsSkippedAsAWhole() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setRecoveryBackoffBaseMs(9000L);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler);

        DualPoolSchedulerSettings.Setting base = settings.recoveryBackoffBaseMs();
        DualPoolSchedulerSettings.Setting ceiling = settings.recoveryBackoffMaxMs();

        assertThat(base.longValue()).as("初值也跟着整对跳过，用代码默认那一对").isEqualTo(500L);
        assertThat(ceiling.longValue()).isEqualTo(5000L);
        assertThat(base.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(ceiling.rejection()).contains("热配置").contains("没写全");
    }

    /** 成员接收退避那一对走同一套：热配置不成立时整对跳到环境属性那一对。 */
    @Test
    void theMemberReceiverBackoffPairFallsThroughAsAWholeToo() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setMemberReceiverBackoffBaseMs(9000L);
        scheduler.setMemberReceiverBackoffMaxMs(100L);
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(scheduler,
                "agent.langchain.wait-member.receiver.backoff-base-ms", "1500",
                "agent.langchain.wait-member.receiver.backoff-max-ms", "3000");

        DualPoolSchedulerSettings.Setting base = settings.memberReceiverBackoffBaseMs();
        DualPoolSchedulerSettings.Setting ceiling = settings.memberReceiverBackoffMaxMs();

        assertThat(base.longValue()).isEqualTo(1500L);
        assertThat(ceiling.longValue()).isEqualTo(3000L);
        assertThat(ceiling.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_PROPERTY);
        assertThat(ceiling.rejection()).contains("热配置").contains("不成立");
    }

    /**
     * 代码默认那一对是自洽的：所以正常路径上一定有一层成立，读数不会落进「保守回退」那一支。
     *
     * <p>这条钉住的是下面那三段往保守值收尾的代码不会在正常路径上被走到——真走到了，说明有人把默认值
     * 改岔了，那时读数里的原因会说明。</p>
     */
    @Test
    void theCodeDefaultPairHoldsSoThereIsAlwaysALevelToUse() {
        DualPoolSchedulerSettings.RoundSettings round = TestSchedulerSettings.propertyOnly().round();

        assertThat(round.globalUnfinishedHighWatermark().source())
                .isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(round.globalUnfinishedLowWatermark().source())
                .isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(round.globalUnfinishedLowWatermark().intValue())
                .isLessThanOrEqualTo(round.globalUnfinishedHighWatermark().intValue());
        assertThat(round.recoveryBackoffMaxMs().longValue())
                .isGreaterThanOrEqualTo(round.recoveryBackoffBaseMs().longValue());
        assertThat(round.memberReceiverBackoffMaxMs().longValue())
                .isGreaterThanOrEqualTo(round.memberReceiverBackoffBaseMs().longValue());
    }

    /**
     * 成对的参数从同一份热配置快照里取：热更新落在两次读之间时，不会拼出一个谁都没配过的组合。
     *
     * <p>做法是让热配置在读第二个参数时换一份：解析器在这一次解析里只认第一份，两个数因此还是
     * 同一个版本里的。</p>
     */
    @Test
    void pairedParametersComeFromOneHotSnapshotPerResolution() {
        AgentLlmProperties firstVersion = new AgentLlmProperties();
        firstVersion.getRuntime().getScheduler().setRecoveryBackoffBaseMs(2000L);
        firstVersion.getRuntime().getScheduler().setRecoveryBackoffMaxMs(6000L);
        AgentLlmProperties secondVersion = new AgentLlmProperties();
        secondVersion.getRuntime().getScheduler().setRecoveryBackoffBaseMs(5000L);
        secondVersion.getRuntime().getScheduler().setRecoveryBackoffMaxMs(2000L);
        AgentLlmLocalConfigLoader loader = Mockito.mock(AgentLlmLocalConfigLoader.class);
        // 第一次取给新版本、之后一直给旧版本：一次解析里只该读一次热配置。
        Mockito.when(loader.current()).thenReturn(Optional.of(firstVersion), Optional.of(secondVersion));

        DualPoolSchedulerSettings.RoundSettings round = new DualPoolSchedulerSettings(
                loader, new MockEnvironment()).round();

        assertThat(round.recoveryBackoffBaseMs().longValue()).isEqualTo(2000L);
        assertThat(round.recoveryBackoffMaxMs().longValue())
                .as("上限来自同一份快照，不会拿新版本的初值去配旧版本的上限")
                .isEqualTo(6000L);
    }

    /** 启动冻结的参数报的是组件在用的值，不是后来从属性源读回来的请求值。 */
    @Test
    void startupFrozenValuesReportWhatTheComponentsActuallyUse() {
        FrozenEffectiveSettings inUse = new FrozenEffectiveSettings();
        inUse.register("agent.langchain.dual-pool.node-worker.core-pool-size",
                "agentLangchainNodeTaskExecutor", 2);
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.langchain.dual-pool.node-worker.core-pool-size", "8");
        DualPoolSchedulerSettings settings = new DualPoolSchedulerSettings(null, environment, inUse);

        DualPoolSchedulerSettings.Setting core = settings.snapshot()
                .get("agent.langchain.dual-pool.node-worker.core-pool-size");

        assertThat(core.intValue()).as("请求了 8，线程池真正在用 2").isEqualTo(2);
        assertThat(core.requested()).as("请求值单独留一份").isEqualTo(8);
        assertThat(core.inUseBy()).containsEntry("agentLangchainNodeTaskExecutor", 2);
        assertThat(core.rejection()).as("两个数不一样要说出来").contains("请求值与实际生效值不同");
        assertThat(core.hotChangeable()).isFalse();
    }

    /** 同一个参数被几个组件读、用的数不一样：并排列出，不替它们挑一个。 */
    @Test
    void aFrozenValueWithSeveralConsumersKeepsEveryConsumersNumber() {
        FrozenEffectiveSettings inUse = new FrozenEffectiveSettings();
        inUse.register("agent.langchain.dual-pool.service-lease-ttl-seconds", "DatabaseDualPoolWorkHandler", 120L);
        inUse.register("agent.langchain.dual-pool.service-lease-ttl-seconds", "RunServiceLeaseKeeper", 60L);
        DualPoolSchedulerSettings settings = new DualPoolSchedulerSettings(
                null, new MockEnvironment(), inUse);

        DualPoolSchedulerSettings.Setting ttl = settings.snapshot()
                .get("agent.langchain.dual-pool.service-lease-ttl-seconds");

        assertThat(ttl.inUseBy())
                .containsEntry("DatabaseDualPoolWorkHandler", 120L)
                .containsEntry("RunServiceLeaseKeeper", 60L);
        assertThat(ttl.value()).isInstanceOf(Map.class);
    }

    /** 没有组件登记过的启动冻结参数：报请求值，并写明它只是请求值。 */
    @Test
    void aFrozenValueNobodyRegisteredIsLabelledAsARequestOnly() {
        DualPoolSchedulerSettings.Setting drain = TestSchedulerSettings.propertyOnly().snapshot()
                .get("agent.langchain.dual-pool.hint-drain-interval-ms");

        assertThat(drain.intValue()).isEqualTo(50);
        assertThat(drain.rejection()).contains("没有组件登记它在用的值");
        assertThat(drain.inUseBy()).isNull();
    }

    /** 启动补扫页数标成要重启：运行期改它不会触发新的补扫。 */
    @Test
    void startupPagesAreMarkedAsNeedingARestart() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.recovery.startup-pages", "3");

        DualPoolSchedulerSettings.Setting pages = settings.snapshot()
                .get("agent.langchain.dual-pool.recovery.startup-pages");

        assertThat(pages.intValue()).isEqualTo(3);
        assertThat(pages.hotChangeable()).as("只在启动补扫那一刻读一次").isFalse();
    }

    /** 进程泳道与部署身份共用同一套归一化：空白与 main-beta 算主泳道，格式不合法直接拒绝。 */
    @Test
    void laneTagUsesTheSameNormalizationAsDeploymentIdentity() {
        assertThat(TestSchedulerSettings.propertyOnly("AF_LANE_TRAFFIC_SCOPE_ID", "main-beta")
                .processLaneTag()).isNull();
        assertThat(TestSchedulerSettings.propertyOnly("AF_LANE_TRAFFIC_SCOPE_ID", " ")
                .processLaneTag()).isNull();
        assertThat(TestSchedulerSettings.propertyOnly("AF_LANE_TRAFFIC_SCOPE_ID", "req01-step2")
                .processLaneTag()).isEqualTo("req01-step2");
        assertThatThrownBy(() -> TestSchedulerSettings.propertyOnly(
                "AF_LANE_TRAFFIC_SCOPE_ID", "Lane_A").processLaneTag())
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 环境属性写了个不是数字的值：用默认值，并把原因写清楚。 */
    @Test
    void aNonNumericPropertyIsReportedAndFallsBackToTheDefault() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.propertyOnly(PER_TURN, "八");

        DualPoolSchedulerSettings.Setting setting = settings.perTurnNewNodeLimit();

        assertThat(setting.intValue()).isEqualTo(8);
        assertThat(setting.source()).isEqualTo(DualPoolSchedulerSettings.SOURCE_DEFAULT);
        assertThat(setting.rejection()).contains("环境属性的值不合法");
    }

    /** 认不出的调度器版本：值照读出来（不换成别的版本），读数里写明新 Run 会被拒绝。 */
    @Test
    void anUnknownSchedulerVersionIsReadableAndMarkedAsRejected() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.propertyOnly(VERSION, "DUAL_POOL_V9");

        DualPoolSchedulerSettings.Setting setting = settings.newRunSchedulerVersion();

        assertThat(setting.textValue()).isEqualTo("DUAL_POOL_V9");
        assertThat(setting.rejection()).contains("认不出的调度器版本");
    }

    /** 冻结类参数：读得出来，但标明改了要重启。 */
    @Test
    void startupFrozenValuesAreReadableAndMarkedAsSuch() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.node-worker.permit-limit", "6");

        DualPoolSchedulerSettings.Setting permits = settings.snapshot()
                .get("agent.langchain.dual-pool.node-worker.permit-limit");
        DualPoolSchedulerSettings.Setting poolSize = settings.snapshot()
                .get("agent.langchain.dual-pool.node-worker.core-pool-size");

        assertThat(permits.intValue()).isEqualTo(6);
        assertThat(permits.hotChangeable()).as("许可上限只能在启动时生效").isFalse();
        assertThat(poolSize.intValue()).as("没配就用 yml 里的默认值").isEqualTo(4);
        assertThat(poolSize.hotChangeable()).isFalse();
    }

    /**
     * 后台维护任务与对账组件读的启动参数也在读数里：值取配置，没有配置时取代码默认，
     * 并标明只在启动时生效、没有组件登记在用的值。
     */
    @Test
    void theSnapshotAlsoReportsThePropertiesReadByBackgroundMaintenanceComponents() {
        DualPoolSchedulerSettings settings = TestSchedulerSettings.propertyOnly(
                "agent.langchain.wait-member.stop.batch-size", "32",
                "agent.langchain.dual-pool.root-tree.active-node-limit", "128");

        Map<String, DualPoolSchedulerSettings.Setting> snapshot = settings.snapshot();

        assertThat(snapshot.get("agent.langchain.wait-member.stop.batch-size").intValue())
                .as("等待成员清理的批大小取环境属性的值").isEqualTo(32);
        assertThat(snapshot.get("agent.langchain.dual-pool.root-tree.active-node-limit").longValue())
                .as("根树活跃节点上限取环境属性的值").isEqualTo(128L);
        DualPoolSchedulerSettings.Setting recoveryInterval =
                snapshot.get("agent.langchain.wait-member.pending-recovery-interval-ms");
        assertThat(recoveryInterval.longValue()).as("没配就用代码默认 30000").isEqualTo(30000L);
        DualPoolSchedulerSettings.Setting stopInterval =
                snapshot.get("agent.langchain.wait-member.stop.interval-ms");
        assertThat(stopInterval.hotChangeable()).as("定时任务的间隔只在启动时读一次").isFalse();
        assertThat(stopInterval.rejection()).contains("没有组件登记它在用的值");
    }

    /**
     * 读数必须覆盖全部双池参数。
     *
     * <p>做法是拿源码里真正读过的属性名来核对：任何一处 {@code @Value} 读的双池参数，读数里必须有；
     * 反过来说，读数里少了一样东西就会失败。这样以后新加参数的人不会漏掉读数——漏了用例会挡住。</p>
     */
    @Test
    void theSnapshotCoversEveryDualPoolPropertyReadAnywhereInTheSources() throws IOException {
        Set<String> readEverywhere = new LinkedHashSet<>();
        for (Path module : List.of(Path.of(System.getProperty("user.dir")),
                Path.of(System.getProperty("user.dir")).resolve("../agentPlatformShared"),
                Path.of(System.getProperty("user.dir")).resolve("../agentToolsShared"))) {
            Path sourceRoot = module.resolve("src/main/java");
            if (!Files.isDirectory(sourceRoot)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(sourceRoot)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    readEverywhere.addAll(dualPoolPropertyKeys(Files.readString(file)));
                }
            }
        }
        Map<String, DualPoolSchedulerSettings.Setting> snapshot = TestSchedulerSettings.propertyOnly().snapshot();

        List<String> missing = new ArrayList<>();
        for (String key : readEverywhere) {
            if (!snapshot.containsKey(key)) {
                missing.add(key);
            }
        }

        assertThat(readEverywhere).as("源码里至少要读得到这些参数，否则这个用例自己失去了意义").isNotEmpty();
        assertThat(missing).as("这些参数在读数里读不到，得补进设置解析组件").isEmpty();
        for (Map.Entry<String, DualPoolSchedulerSettings.Setting> entry : snapshot.entrySet()) {
            assertThat(entry.getValue().source()).as(entry.getKey()).isNotBlank();
            assertThat(entry.getValue().value()).as(entry.getKey()).isNotNull();
        }
    }


    /** 从一段源码里挑出读双池参数的属性名（`@Value` 与定时任务的定时间隔都算）。 */
    private static Set<String> dualPoolPropertyKeys(String source) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile(
                "agent\\.langchain\\.(?:dual-pool|wait-member)\\.[a-z0-9.\\-]+").matcher(source);
        while (matcher.find()) {
            String key = matcher.group();
            // 只认完整的属性名：后面跟着冒号（@Value 的默认值）或者引号收尾。
            // 拼接出来的前缀（常量 + 后缀）会匹配到半截名字，以点结尾的那种不算一个参数名。
            if (key.endsWith(".")) {
                continue;
            }
            int end = matcher.end();
            if (end < source.length()) {
                char next = source.charAt(end);
                if (next == ':' || next == '"' || next == '}') {
                    keys.add(key);
                }
            }
        }
        return keys;
    }
}
