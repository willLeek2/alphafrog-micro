package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentLlmHotConfigNotSyncedException;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.workitem.UnknownSchedulerVersionException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 新 Run 调度器版本的解析规则。
 *
 * <p>盯一件事：认不出的版本必须失败关闭，没配置时使用第二版作为默认值。</p>
 */
class SchedulerVersionPolicyTest {

    private static final String VERSION_KEY = "agent.langchain.dual-pool.new-run-scheduler-version";

    private static SchedulerVersionPolicy policy(MockEnvironment environment) {
        // 与生产同一条路：版本由设置解析组件按「热配置 → 环境属性 → 代码默认」取，这里只给环境属性。
        return new SchedulerVersionPolicy(new DualPoolSchedulerSettings(null, environment));
    }

    @Test
    void unconfiguredFallsBackToDualPoolV2() {
        assertThat(policy(new MockEnvironment()).versionForNewRun()).isEqualTo("DUAL_POOL_V2");
    }

    @Test
    void explicitDualPoolV2IsKept() {
        MockEnvironment environment = new MockEnvironment().withProperty(VERSION_KEY, "DUAL_POOL_V2");
        assertThat(policy(environment).versionForNewRun())
                .as("显式配置的新版本要原样用上：执行链已接通，用不用由配置决定")
                .isEqualTo("DUAL_POOL_V2");
    }

    @Test
    void theOnlyLiveVersionIsRecognisedAsTheDualPoolLayer() {
        SchedulerVersionPolicy policy = policy(new MockEnvironment());
        assertThat(policy.isDualPoolFamily("DUAL_POOL_V2"))
                .as("代码里只剩一个可执行版本，创建路径按它受理")
                .isTrue();
        AgentRun v2 = new AgentRun();
        v2.setSchedulerVersion("DUAL_POOL_V2");
        assertThat(policy.isDualPoolFamily(v2)).isTrue();
        assertThat(policy.isDualPool(v2)).isTrue();
        assertThatThrownBy(() -> policy.isDualPoolFamily("DUAL_POOL_V1"))
                .as("已下线的双池骨架不再被认成可执行版本")
                .isInstanceOf(UnknownSchedulerVersionException.class);
        assertThatThrownBy(() -> policy.isDualPoolFamily("LEGACY"))
                .as("已下线的旧路径不再被认成可执行版本")
                .isInstanceOf(UnknownSchedulerVersionException.class);
    }

    @Test
    void unknownConfiguredVersionFailsClosed() {
        MockEnvironment environment = new MockEnvironment().withProperty(VERSION_KEY, "DUAL_POOL_V9");
        assertThatThrownBy(() -> policy(environment).versionForNewRun())
                .isInstanceOf(UnknownSchedulerVersionException.class)
                .hasMessageContaining("DUAL_POOL_V9");
    }

    @Test
    void unknownVersionAlreadyRecordedOnARunFailsClosedToo() {
        AgentRun run = new AgentRun();
        run.setSchedulerVersion("DUAL_POOL_V9");
        assertThatThrownBy(() -> policy(new MockEnvironment()).versionOf(run))
                .as("已经落库的版本不认识时不能回落到任何一个已知版本")
                .isInstanceOf(UnknownSchedulerVersionException.class);
    }

    @Test
    void refusesToFreezeVersionBeforeNacosWritesTheCache() {
        AgentLlmLocalConfigLoader loader = Mockito.mock(AgentLlmLocalConfigLoader.class);
        Mockito.when(loader.hotConfigIsAuthoritative()).thenReturn(false);
        SchedulerVersionPolicy policy = new SchedulerVersionPolicy(
                new DualPoolSchedulerSettings(loader, new MockEnvironment().withProperty(VERSION_KEY, "LEGACY")));
        assertThatThrownBy(policy::versionForNewRun)
                .as("Nacos 还没把覆盖写进缓存时，不得用环境里的 LEGACY 冻结新 Run")
                .isInstanceOf(AgentLlmHotConfigNotSyncedException.class);
    }

    @Test
    void usesHotConfigVersionAfterNacosCacheIsAuthoritative() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setNewRunSchedulerVersion("DUAL_POOL_V2");
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(
                scheduler, VERSION_KEY, "LEGACY");
        assertThat(new SchedulerVersionPolicy(settings).versionForNewRun())
                .as("Nacos 覆盖进缓存之后，热配置的 V2 压过环境属性 LEGACY")
                .isEqualTo("DUAL_POOL_V2");
    }

    @Test
    void laneProcessRejectsPropertyFallbackEvenAfterCacheIsAuthoritative() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(
                scheduler,
                VERSION_KEY, "LEGACY",
                DualPoolSchedulerSettings.LANE_TRAFFIC_SCOPE_ID, "stage3-dag-0922");
        assertThatThrownBy(() -> new SchedulerVersionPolicy(settings).versionForNewRun())
                .as("泳道覆盖若没带调度器版本，不得用环境属性 LEGACY 冻进库")
                .isInstanceOf(AgentLlmHotConfigNotSyncedException.class)
                .hasMessageContaining("热配置")
                .hasMessageContaining("property");
    }

    @Test
    void laneProcessKeepsHotConfigVersion() {
        AgentLlmProperties.Scheduler scheduler = new AgentLlmProperties.Scheduler();
        scheduler.setNewRunSchedulerVersion("DUAL_POOL_V2");
        DualPoolSchedulerSettings settings = TestSchedulerSettings.hot(
                scheduler,
                VERSION_KEY, "LEGACY",
                DualPoolSchedulerSettings.LANE_TRAFFIC_SCOPE_ID, "stage3-dag-0922");
        assertThat(new SchedulerVersionPolicy(settings).versionForNewRun())
                .as("泳道覆盖写了 V2 时，按热配置冻结")
                .isEqualTo("DUAL_POOL_V2");
    }

    @Test
    void laneProcessReadsCamelCaseSchedulerVersionWhenObjectMapperUsesSnakeCase() throws Exception {
        Path configFile = Files.createTempFile("agent-llm", ".json");
        Files.writeString(configFile, """
                {"runtime":{"scheduler":{"newRunSchedulerVersion":"DUAL_POOL_V2"}}}
                """, StandardCharsets.UTF_8);
        ObjectMapper snake = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(snake);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        loader.applyNacosWrittenFile(configFile.toString());

        DualPoolSchedulerSettings settings = new DualPoolSchedulerSettings(
                loader,
                new MockEnvironment()
                        .withProperty(VERSION_KEY, "LEGACY")
                        .withProperty(DualPoolSchedulerSettings.LANE_TRAFFIC_SCOPE_ID, "stage3-dag-0922"));
        assertThat(settings.newRunSchedulerVersion().source())
                .isEqualTo(DualPoolSchedulerSettings.SOURCE_HOT_CONFIG);
        assertThat(new SchedulerVersionPolicy(settings).versionForNewRun())
                .as("缓存文件按 camelCase 解析，应用 ObjectMapper 即使是 SNAKE_CASE 也不回落到 yml LEGACY")
                .isEqualTo("DUAL_POOL_V2");
    }
}
