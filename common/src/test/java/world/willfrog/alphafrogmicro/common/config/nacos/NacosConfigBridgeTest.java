package world.willfrog.alphafrogmicro.common.config.nacos;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * NacosConfigBridge 单元测试
 */
class NacosConfigBridgeTest {

    private ObjectMapper objectMapper;
    private MockEnvironment environment;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        environment = new MockEnvironment();
    }

    // ==================== resolveSubscriptions 测试 ====================

    @Test
    void resolveSubscriptions_shouldParseMultipleSubscriptions() {
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "code-refine.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].group", "alphafrog-config");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file", "/app/config-dynamic/code-refine.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].data-id", "agent-llm.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].group", "alphafrog-config");
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].target-file", "/app/config-dynamic/agent-llm.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[2].data-id", "finance-record-channel.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[2].group", "alphafrog-config");
        environment.setProperty("alphafrog.config.nacos.subscriptions[2].target-file", "/app/config-dynamic/finance-record-channel.local.json");

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        List<NacosConfigBridge.Subscription> subscriptions = invokeResolveSubscriptions(bridge);

        assertEquals(3, subscriptions.size());
        assertEquals("code-refine.json", subscriptions.get(0).getDataId());
        assertEquals("/app/config-dynamic/code-refine.json", subscriptions.get(0).getTargetFile());
        assertEquals("agent-llm.json", subscriptions.get(1).getDataId());
        assertEquals("/app/config-dynamic/agent-llm.json", subscriptions.get(1).getTargetFile());
        assertEquals("finance-record-channel.json", subscriptions.get(2).getDataId());
        assertEquals("/app/config-dynamic/finance-record-channel.local.json", subscriptions.get(2).getTargetFile());
    }

    @Test
    void resolveSubscriptions_shouldFallbackToLegacy_whenSubscriptionsEmpty() {
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.data-id", "code-refine.json");
        environment.setProperty("alphafrog.config.nacos.group", "alphafrog-config");
        // agent.flow.code-refine.config-file 通过 @Value 注入字段，在纯 new 实例中不会自动设置
        // 需要通过反射注入
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "dataId", "code-refine.json");
        injectValueField(bridge, "group", "alphafrog-config");
        injectValueField(bridge, "configFilePath", "/app/config-dynamic/code-refine.json");

        List<NacosConfigBridge.Subscription> subscriptions = invokeResolveSubscriptions(bridge);

        assertEquals(1, subscriptions.size());
        assertEquals("code-refine.json", subscriptions.get(0).getDataId());
        assertEquals("alphafrog-config", subscriptions.get(0).getGroup());
        assertEquals("/app/config-dynamic/code-refine.json", subscriptions.get(0).getTargetFile());
    }

    @Test
    void resolveSubscriptions_shouldFilterInvalidSubscriptions() {
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        // data-id 为空
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file", "/app/config-dynamic/test.json");
        // target-file 为空：仍订阅，只写内存、不写盘
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].data-id", "memory-only.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].target-file", "");
        // 有效
        environment.setProperty("alphafrog.config.nacos.subscriptions[2].data-id", "valid.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[2].target-file", "/app/config-dynamic/valid.json");

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        List<NacosConfigBridge.Subscription> subscriptions = invokeResolveSubscriptions(bridge);

        assertEquals(2, subscriptions.size());
        assertEquals("memory-only.json", subscriptions.get(0).getDataId());
        assertEquals("valid.json", subscriptions.get(1).getDataId());
    }

    @Test
    void resolveSubscriptions_shouldUseDefaultGroup_whenGroupBlank() {
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.group", "default-group");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "test.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file", "/app/config-dynamic/test.json");
        // group 未设置

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "default-group");

        List<NacosConfigBridge.Subscription> subscriptions = invokeResolveSubscriptions(bridge);

        assertEquals(1, subscriptions.size());
        assertEquals("default-group", subscriptions.get(0).getGroup());
    }

    // ==================== writeConfigToFile 测试 ====================

    @Test
    void constructor_shouldFallbackToLocalObjectMapper_whenNoObjectMapperBean(@TempDir Path tempDir) throws Exception {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        NacosConfigBridge bridge = new NacosConfigBridge(
                factory.getBeanProvider(ObjectMapper.class),
                environment,
                factory.getBeanProvider(ApplicationEventPublisher.class));
        Path targetFile = tempDir.resolve("test-config.json");
        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("test.json");
        sub.setGroup("test-group");
        sub.setTargetFile(targetFile.toString());

        invokeWriteConfigToFile(bridge, sub, "{\"key\":\"value\"}");

        assertEquals("{\"key\":\"value\"}", Files.readString(targetFile));
    }

    @Test
    void writeConfigToFile_shouldWriteValidJson(@TempDir Path tempDir) throws Exception {
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        Path targetFile = tempDir.resolve("test-config.json");
        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("test.json");
        sub.setGroup("test-group");
        sub.setTargetFile(targetFile.toString());

        String jsonContent = "{\"key\":\"value\",\"number\":42}";
        invokeWriteConfigToFile(bridge, sub, jsonContent);

        assertTrue(Files.exists(targetFile));
        String readBack = Files.readString(targetFile);
        assertEquals(jsonContent, readBack);
    }

    @Test
    void writeConfigToFile_shouldRejectInvalidJson(@TempDir Path tempDir) throws Exception {
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        Path targetFile = tempDir.resolve("test-config.json");
        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("test.json");
        sub.setGroup("test-group");
        sub.setTargetFile(targetFile.toString());

        String invalidJson = "{\"key\":\"value\""; // 不完整的 JSON
        invokeWriteConfigToFile(bridge, sub, invalidJson);

        // 无效 JSON 应在移动到目标文件前被拒绝，避免生成损坏配置。
        assertFalse(Files.exists(targetFile));
    }

    @Test
    void writeConfigToFile_shouldNotLeaveBackupOnSuccess(@TempDir Path tempDir) throws Exception {
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        Path targetFile = tempDir.resolve("test-config.json");
        String oldContent = "{\"old\":true}";
        Files.writeString(targetFile, oldContent);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("test.json");
        sub.setGroup("test-group");
        sub.setTargetFile(targetFile.toString());

        String newContent = "{\"new\":true}";
        invokeWriteConfigToFile(bridge, sub, newContent);

        String readBack = Files.readString(targetFile);
        assertEquals(newContent, readBack);

        List<Path> backups = Files.list(tempDir)
                .filter(p -> p.getFileName().toString().startsWith("test-config.json.backup."))
                .toList();
        assertEquals(0, backups.size());
    }

    @Test
    void writeConfigToFile_shouldKeepExistingFileWhenJsonInvalid(@TempDir Path tempDir) throws Exception {
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        Path targetFile = tempDir.resolve("test-config.json");
        String oldContent = "{\"old\":true}";
        Files.writeString(targetFile, oldContent);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("test.json");
        sub.setGroup("test-group");
        sub.setTargetFile(targetFile.toString());

        String invalidJson = "{\"broken\":"; // 无效 JSON，readTree 会失败
        invokeWriteConfigToFile(bridge, sub, invalidJson);

        String readBack = Files.readString(targetFile);
        assertEquals(oldContent, readBack);
        List<Path> backups = Files.list(tempDir)
                .filter(p -> p.getFileName().toString().startsWith("test-config.json.backup."))
                .toList();
        assertEquals(0, backups.size());
    }

    // ==================== init 测试（mock ConfigService） ====================

    @Test
    void init_shouldGetInitialConfigAndRegisterListener(@TempDir Path tempDir) throws Exception {
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.server-addr", "127.0.0.1:8848");
        Path targetFile = tempDir.resolve("nacos-config.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "nacos-config.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file", targetFile.toString());

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        ConfigService mockConfigService = mock(ConfigService.class);
        // listener 回调不再直接信任推送内容，而是整链重解析（getConfig），所以按调用次序给值：
        // 第 1 次（初始加载）返回旧内容，之后每次重解析返回最新内容。
        when(mockConfigService.getConfig(anyString(), anyString(), anyLong()))
                .thenReturn("{\"from\":\"nacos\"}", "{\"updated\":true}");

        // 将 mock 的 ConfigService 注入
        java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(bridge, mockConfigService);

        java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                "subscribe", NacosConfigBridge.Subscription.class);
        subscribeMethod.setAccessible(true);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("nacos-config.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile(targetFile.toString());
        subscribeMethod.invoke(bridge, sub);

        // 验证 getConfig 被调用
        verify(mockConfigService).getConfig("nacos-config.json", "alphafrog-config", 5000L);
        // 验证 listener 被注册
        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("nacos-config.json"), eq("alphafrog-config"), listenerCaptor.capture());

        // 验证初始配置已写入文件
        assertTrue(Files.exists(targetFile));
        assertEquals("{\"from\":\"nacos\"}", Files.readString(targetFile));

        // 模拟 Nacos 推送
        Listener listener = listenerCaptor.getValue();
        listener.receiveConfigInfo("{\"updated\":true}");

        // 验证更新后的配置已写入
        assertEquals("{\"updated\":true}", Files.readString(targetFile));

        listener.receiveConfigInfo("   ");
        assertEquals("{\"updated\":true}", Files.readString(targetFile));
    }

    @Test
    void receiveConfigInfo_shouldDeleteOverlayFileWhenContentBlank(@TempDir Path tempDir) throws Exception {
        Path targetFile = tempDir.resolve("agent-prompt-overlay.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        // listener 收到空白推送后走整链重解析：第 1 次（初始加载）有内容，之后重解析返回空白（overlay 已删）。
        when(mockConfigService.getConfig(eq("agent-prompt-overlay.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"formatVersion\":1,\"prompts\":{}}", "   ");

        java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(bridge, mockConfigService);

        java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                "subscribe", NacosConfigBridge.Subscription.class);
        subscribeMethod.setAccessible(true);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("agent-prompt-overlay.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile(targetFile.toString());
        subscribeMethod.invoke(bridge, sub);

        assertEquals("{\"formatVersion\":1,\"prompts\":{}}", Files.readString(targetFile));

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("agent-prompt-overlay.json"), eq("alphafrog-config"),
                listenerCaptor.capture());
        Listener listener = listenerCaptor.getValue();

        listener.receiveConfigInfo("   ");
        assertFalse(Files.exists(targetFile));

        Files.writeString(targetFile, "{\"formatVersion\":1,\"prompts\":{}}");
        listener.receiveConfigInfo(null);
        assertFalse(Files.exists(targetFile));
    }

    @Test
    void subscribe_shouldDeleteLeftoverOverlayFileWhenInitialConfigBlank(@TempDir Path tempDir) throws Exception {
        Path targetFile = tempDir.resolve("agent-prompt-overlay.local.json");
        Files.writeString(targetFile, "{\"formatVersion\":1,\"prompts\":{}}");

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-prompt-overlay.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("   ");

        java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(bridge, mockConfigService);

        java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                "subscribe", NacosConfigBridge.Subscription.class);
        subscribeMethod.setAccessible(true);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("agent-prompt-overlay.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile(targetFile.toString());
        subscribeMethod.invoke(bridge, sub);

        assertFalse(Files.exists(targetFile));
    }

    @Test
    void refreshSubscriptions_shouldPullLatestConfigWhenListenerMissesUpdate(@TempDir Path tempDir) throws Exception {
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"version\":\"v13\"}", "{\"version\":\"v14\"}");

        java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(bridge, mockConfigService);

        java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                "subscribe", NacosConfigBridge.Subscription.class);
        subscribeMethod.setAccessible(true);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("agent-llm.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile(targetFile.toString());
        subscribeMethod.invoke(bridge, sub);

        assertEquals("{\"version\":\"v13\"}", Files.readString(targetFile));

        bridge.refreshSubscriptions();

        assertEquals("{\"version\":\"v14\"}", Files.readString(targetFile));
        verify(mockConfigService, times(2)).getConfig("agent-llm.json", "alphafrog-config", 5000L);
    }

    @Test
    void refreshSubscriptions_shouldDeleteOverlayFileWhenLatestBlank(@TempDir Path tempDir) throws Exception {
        Path targetFile = tempDir.resolve("agent-prompt-overlay.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-prompt-overlay.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"formatVersion\":1,\"prompts\":{}}", "   ");

        java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
        configServiceField.setAccessible(true);
        configServiceField.set(bridge, mockConfigService);

        java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                "subscribe", NacosConfigBridge.Subscription.class);
        subscribeMethod.setAccessible(true);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("agent-prompt-overlay.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile(targetFile.toString());
        subscribeMethod.invoke(bridge, sub);

        assertEquals("{\"formatVersion\":1,\"prompts\":{}}", Files.readString(targetFile));

        bridge.refreshSubscriptions();

        assertFalse(Files.exists(targetFile));
        verify(mockConfigService, times(2)).getConfig("agent-prompt-overlay.json", "alphafrog-config", 5000L);
    }

    @Test
    void subscribe_shouldClearNacosLocalSnapshotBeforeInitialGet(@TempDir Path tempDir) throws Exception {
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
            injectValueField(bridge, "serverAddr", "nacos:8848");
            injectValueField(bridge, "namespace", "");
            injectValueField(bridge, "group", "alphafrog-config");

            Path snapshotFile = tempDir.resolve(Path.of(
                    "nacos", "config", "fixed-nacos_8848", "nacos",
                    "snapshot", "alphafrog-config", "agent-llm.json"));
            Files.createDirectories(snapshotFile.getParent());
            Files.writeString(snapshotFile, "{\"version\":\"v13\"}");

            ConfigService mockConfigService = mock(ConfigService.class);
            when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-config"), anyLong()))
                    .thenReturn("{\"version\":\"v14\"}");

            java.lang.reflect.Field configServiceField = NacosConfigBridge.class.getDeclaredField("configService");
            configServiceField.setAccessible(true);
            configServiceField.set(bridge, mockConfigService);

            java.lang.reflect.Method subscribeMethod = NacosConfigBridge.class.getDeclaredMethod(
                    "subscribe", NacosConfigBridge.Subscription.class);
            subscribeMethod.setAccessible(true);

            NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
            sub.setDataId("agent-llm.json");
            sub.setGroup("alphafrog-config");
            sub.setTargetFile(tempDir.resolve("agent-llm.local.json").toString());
            subscribeMethod.invoke(bridge, sub);

            assertFalse(Files.exists(snapshotFile));
            verify(mockConfigService).getConfig("agent-llm.json", "alphafrog-config", 5000L);
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    // ==================== 泳道 → 主 Beta 候选链测试 ====================

    @Test
    void subscribe_shouldWriteMainBetaContent_whenNoScopeIdAndOnlyMainPresent(@TempDir Path tempDir) throws Exception {
        // 场景 a：无 scopeId，仅主 data-id 有内容 → 写入主内容，且只有单候选/单 listener
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"main-beta\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));

        assertEquals("{\"from\":\"main-beta\"}", Files.readString(targetFile));
        verify(mockConfigService, times(1)).getConfig(anyString(), anyString(), anyLong());
        verify(mockConfigService, times(1)).addListener(anyString(), anyString(), any(Listener.class));
    }

    @Test
    void subscribe_shouldPreferLaneContent_whenScopeIdSetAndBothPresent(@TempDir Path tempDir) throws Exception {
        // 场景 b：scopeId=lane-demo、泳道+主都有 → 用泳道内容。
        // 解析按候选顺序短路（第一条非空生效），泳道命中后主 data-id 不再查询；
        // 「先 lane 后主」的完整调用顺序断言在回落场景（listener_shouldFallBackToMainBeta...）里覆盖。
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"lane-demo\"}");
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"main-beta\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));

        assertEquals("{\"from\":\"lane-demo\"}", Files.readString(isolatedCache(targetFile)));
        assertFalse(Files.exists(targetFile), "泳道不得写入与主环境共用的缓存路径");
        // 泳道候选第一个被查且命中即短路，主 data-id 未被查询
        InOrder inOrder = inOrder(mockConfigService);
        inOrder.verify(mockConfigService).getConfig("lane-demo.agent-llm.json", "alphafrog-beta-config", 5000L);
        verify(mockConfigService, never()).getConfig(eq("agent-llm.json"), anyString(), anyLong());
        // 候选链上每一条都挂了 listener（泳道 + 主）
        verify(mockConfigService).addListener(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), any(Listener.class));
        verify(mockConfigService).addListener(eq("agent-llm.json"), eq("alphafrog-beta-config"), any(Listener.class));
    }

    @Test
    void subscribe_shouldPublishEventAfterWritingLaneOverlay(@TempDir Path tempDir) throws Exception {
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, publisher);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"runtime\":{\"scheduler\":{\"newRunSchedulerVersion\":\"DUAL_POOL_V2\"}}}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));

        ArgumentCaptor<NacosLocalConfigWrittenEvent> captor =
                ArgumentCaptor.forClass(NacosLocalConfigWrittenEvent.class);
        verify(publisher).publishEvent(captor.capture());
        NacosLocalConfigWrittenEvent event = captor.getValue();
        assertEquals(isolatedCache(targetFile).toString(), event.getTargetFile());
        assertEquals("agent-llm.json", event.getDataId());
        assertEquals("lane-demo.agent-llm.json", event.getEffectiveDataId());
        assertEquals("initial-load", event.getWriteSource());
        assertTrue(Files.readString(isolatedCache(targetFile)).contains("DUAL_POOL_V2"));
    }

    @Test
    void subscribe_shouldKeepLocalFileUntouched_whenWholeChainEmpty(@TempDir Path tempDir) throws Exception {
        // 场景 c（非 overlay）：整链全空 → 不写文件，已有本地文件保留不动
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        String oldLocal = "{\"from\":\"old-local\"}";
        Files.writeString(targetFile, oldLocal);

        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn(null);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("   ");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));

        assertEquals(oldLocal, Files.readString(targetFile));
        // 整链两条候选都被查过
        verify(mockConfigService).getConfig("lane-demo.agent-llm.json", "alphafrog-beta-config", 5000L);
        verify(mockConfigService).getConfig("agent-llm.json", "alphafrog-beta-config", 5000L);
    }

    @Test
    void subscribe_shouldDeleteLocalOverlayFile_whenWholeChainEmpty(@TempDir Path tempDir) throws Exception {
        // 场景 c（overlay）：整链全空 → 删本地文件，并发布事件让加载器立刻回落权威默认
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-prompt-overlay.local.json");
        Path isolated = isolatedCache(targetFile);
        Files.createDirectories(isolated.getParent());
        Files.writeString(isolated, "{\"formatVersion\":1,\"prompts\":{}}");

        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, publisher);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-prompt-overlay.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn(null);
        when(mockConfigService.getConfig(eq("agent-prompt-overlay.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn(null);
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-prompt-overlay.json", "alphafrog-beta-config", targetFile));

        assertFalse(Files.exists(isolated));
        verify(mockConfigService).getConfig("lane-demo.agent-prompt-overlay.json", "alphafrog-beta-config", 5000L);
        verify(mockConfigService).getConfig("agent-prompt-overlay.json", "alphafrog-beta-config", 5000L);
        ArgumentCaptor<NacosLocalConfigWrittenEvent> captor =
                ArgumentCaptor.forClass(NacosLocalConfigWrittenEvent.class);
        verify(publisher).publishEvent(captor.capture());
        NacosLocalConfigWrittenEvent event = captor.getValue();
        assertEquals("agent-prompt-overlay.json", event.getDataId());
        assertEquals("initial-load", event.getWriteSource());
    }

    @Test
    void listener_shouldFallBackToMainBeta_whenLaneConfigDeleted(@TempDir Path tempDir) throws Exception {
        // 场景 d：泳道先存在后删除，listener 推送触发整链重解析 → 回落主 Beta 内容写进 target，
        // 本地不残留泳道 JSON；getConfig 实际调用顺序为先 lane 后主
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"lane-demo\"}", null);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"main-beta\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));
        assertEquals("{\"from\":\"lane-demo\"}", Files.readString(isolatedCache(targetFile)));

        // 泳道 listener 收到「泳道配置被删」的推送（此时 getConfig(lane) 已返回 null）
        ArgumentCaptor<Listener> laneListenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"),
                laneListenerCaptor.capture());
        laneListenerCaptor.getValue().receiveConfigInfo(null);

        // 整链重解析：泳道空 → 主 Beta 内容写入，覆盖掉旧泳道 JSON
        assertEquals("{\"from\":\"main-beta\"}", Files.readString(isolatedCache(targetFile)));
        InOrder inOrder = inOrder(mockConfigService);
        inOrder.verify(mockConfigService).getConfig("lane-demo.agent-llm.json", "alphafrog-beta-config", 5000L);
        inOrder.verify(mockConfigService).getConfig("agent-llm.json", "alphafrog-beta-config", 5000L);
    }

    @Test
    void refresh_shouldFallBackToMainBeta_whenLaneConfigDeleted(@TempDir Path tempDir) throws Exception {
        // 场景 d 的定时刷新触发版：泳道删除后 refresh 重解析整链 → 回落主 Beta
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");
        injectValueField(bridge, "enabled", true);

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"lane-demo\"}", null);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"main-beta\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));
        assertEquals("{\"from\":\"lane-demo\"}", Files.readString(isolatedCache(targetFile)));

        bridge.refreshSubscriptions();

        assertEquals("{\"from\":\"main-beta\"}", Files.readString(isolatedCache(targetFile)));
    }

    @Test
    void resolveChain_shouldOnlyEverQuerySubscriptionGroup_whenScopeIdSet(@TempDir Path tempDir) throws Exception {
        // 组隔离断言：scopeId 设置时，初始加载/定时刷新/两条 listener 回调的全部 getConfig
        // 调用都只用订阅组，绝不以其它 group 查询（不跨组回退）
        environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
        injectValueField(bridge, "group", "alphafrog-beta-config");
        injectValueField(bridge, "enabled", true);

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("lane-demo.agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"lane-demo\"}");
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-beta-config"), anyLong()))
                .thenReturn("{\"from\":\"main-beta\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config", targetFile));
        bridge.refreshSubscriptions();

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService, times(2)).addListener(anyString(), eq("alphafrog-beta-config"), listenerCaptor.capture());
        for (Listener listener : listenerCaptor.getAllValues()) {
            listener.receiveConfigInfo("{\"touched\":true}");
        }

        ArgumentCaptor<String> groupCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockConfigService, atLeastOnce()).getConfig(anyString(), groupCaptor.capture(), anyLong());
        assertTrue(groupCaptor.getAllValues().stream().allMatch("alphafrog-beta-config"::equals),
                "getConfig 只能用订阅组，实际调用过的组: " + groupCaptor.getAllValues());
    }

    @Test
    void subscribe_shouldClearSnapshotsForAllChainCandidates_whenScopeIdSet(@TempDir Path tempDir) throws Exception {
        // 候选链上每一条的 Nacos 本地快照都要清（残留泳道快照可能遮蔽已删除的泳道配置）
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            environment.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-demo");
            NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment);
            injectValueField(bridge, "serverAddr", "nacos:8848");
            injectValueField(bridge, "namespace", "");
            injectValueField(bridge, "group", "alphafrog-beta-config");

            Path snapshotDir = tempDir.resolve(Path.of(
                    "nacos", "config", "fixed-nacos_8848", "nacos",
                    "snapshot", "alphafrog-beta-config"));
            Path laneSnapshot = snapshotDir.resolve("lane-demo.agent-llm.json");
            Path mainSnapshot = snapshotDir.resolve("agent-llm.json");
            Files.createDirectories(snapshotDir);
            Files.writeString(laneSnapshot, "{\"from\":\"lane-stale\"}");
            Files.writeString(mainSnapshot, "{\"from\":\"main-stale\"}");

            ConfigService mockConfigService = mock(ConfigService.class);
            when(mockConfigService.getConfig(anyString(), eq("alphafrog-beta-config"), anyLong()))
                    .thenReturn("{\"version\":\"fresh\"}");
            injectConfigService(bridge, mockConfigService);

            invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-beta-config",
                    tempDir.resolve("agent-llm.local.json")));

            assertFalse(Files.exists(laneSnapshot));
            assertFalse(Files.exists(mainSnapshot));
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void subscribe_shouldWriteMemorySnapshotAndNotLeaveBackup(@TempDir Path tempDir) throws Exception {
        Path targetFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(targetFile, "{\"from\":\"old\"}");
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, null, memory);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"from\":\"nacos\"}");
        injectConfigService(bridge, mockConfigService);

        invokeSubscribe(bridge, subscription("agent-llm.json", "alphafrog-config", targetFile));

        assertEquals("{\"from\":\"nacos\"}", Files.readString(targetFile));
        assertArrayEquals("{\"from\":\"nacos\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                memory.get("agent-llm.json").orElseThrow());
        List<Path> backups = Files.list(tempDir)
                .filter(p -> p.getFileName().toString().startsWith("agent-llm.local.json.backup."))
                .toList();
        assertEquals(0, backups.size());
    }

    @Test
    void subscribe_shouldApplyMemoryOnlyWhenTargetFileBlank() throws Exception {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, null, memory);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("agent-llm.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"from\":\"memory\"}");
        injectConfigService(bridge, mockConfigService);

        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId("agent-llm.json");
        sub.setGroup("alphafrog-config");
        sub.setTargetFile("");
        invokeSubscribe(bridge, sub);

        assertArrayEquals("{\"from\":\"memory\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                memory.get("agent-llm.json").orElseThrow());
    }

    @Test
    void init_shouldContinueOtherSubscriptionsWhenOneSubscribeFails(@TempDir Path tempDir) throws Exception {
        Path okFile = tempDir.resolve("ok.json");
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "fail.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file",
                tempDir.resolve("fail.json").toString());
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].data-id", "ok.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[1].target-file", okFile.toString());

        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, null, memory);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("fail.json"), eq("alphafrog-config"), anyLong()))
                .thenThrow(new com.alibaba.nacos.api.exception.NacosException(500, "subscribe-fail"));
        when(mockConfigService.getConfig(eq("ok.json"), eq("alphafrog-config"), anyLong()))
                .thenReturn("{\"ok\":true}");
        injectConfigService(bridge, mockConfigService);

        bridge.init();

        assertTrue(memory.get("ok.json").isPresent());
        assertTrue(memory.get("fail.json").isEmpty());
        verify(mockConfigService).addListener(eq("ok.json"), eq("alphafrog-config"), any(Listener.class));
        verify(mockConfigService, never()).addListener(eq("fail.json"), anyString(), any(Listener.class));
    }

    @Test
    void refreshSubscriptions_shouldRetryFailedSubscriptionUntilActive(@TempDir Path tempDir) throws Exception {
        Path failFile = tempDir.resolve("retry.json");
        environment.setProperty("alphafrog.config.nacos.enabled", "true");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].data-id", "retry.json");
        environment.setProperty("alphafrog.config.nacos.subscriptions[0].target-file", failFile.toString());

        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        NacosConfigBridge bridge = new NacosConfigBridge(objectMapper, environment, null, memory);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "alphafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("retry.json"), eq("alphafrog-config"), anyLong()))
                .thenThrow(new com.alibaba.nacos.api.exception.NacosException(500, "first-fail"))
                .thenReturn("{\"retried\":true}");
        injectConfigService(bridge, mockConfigService);

        bridge.init();
        assertTrue(memory.get("retry.json").isEmpty());
        verify(mockConfigService, never()).addListener(eq("retry.json"), anyString(), any(Listener.class));

        bridge.refreshSubscriptions();

        assertArrayEquals("{\"retried\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                memory.get("retry.json").orElseThrow());
        verify(mockConfigService).addListener(eq("retry.json"), eq("alphafrog-config"), any(Listener.class));
    }

    private static Path isolatedCache(Path configured) {
        return Path.of(NacosLocalCachePaths.isolate(configured.toString(), "lane-demo"));
    }

    // ==================== 反射辅助方法 ====================

    @SuppressWarnings("unchecked")
    private List<NacosConfigBridge.Subscription> invokeResolveSubscriptions(NacosConfigBridge bridge) {
        try {
            java.lang.reflect.Method method = NacosConfigBridge.class.getDeclaredMethod("resolveSubscriptions");
            method.setAccessible(true);
            return (List<NacosConfigBridge.Subscription>) method.invoke(bridge);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void invokeWriteConfigToFile(NacosConfigBridge bridge, NacosConfigBridge.Subscription sub, String content) {
        try {
            java.lang.reflect.Method method = NacosConfigBridge.class.getDeclaredMethod(
                    "writeConfigToFile", NacosConfigBridge.Subscription.class, String.class);
            method.setAccessible(true);
            method.invoke(bridge, sub, content);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void injectValueField(NacosConfigBridge bridge, String fieldName, Object value) {
        try {
            java.lang.reflect.Field field = NacosConfigBridge.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(bridge, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void injectConfigService(NacosConfigBridge bridge, ConfigService configService) {
        try {
            java.lang.reflect.Field field = NacosConfigBridge.class.getDeclaredField("configService");
            field.setAccessible(true);
            field.set(bridge, configService);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void invokeSubscribe(NacosConfigBridge bridge, NacosConfigBridge.Subscription sub) {
        try {
            java.lang.reflect.Method method = NacosConfigBridge.class.getDeclaredMethod(
                    "subscribe", NacosConfigBridge.Subscription.class);
            method.setAccessible(true);
            method.invoke(bridge, sub);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private NacosConfigBridge.Subscription subscription(String dataId, String group, Path targetFile) {
        NacosConfigBridge.Subscription sub = new NacosConfigBridge.Subscription();
        sub.setDataId(dataId);
        sub.setGroup(group);
        sub.setTargetFile(targetFile.toString());
        return sub;
    }
}
