package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.compaction.ToolOutputCompactionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具缓存普通键自检。
 *
 * <p>缓存读写只认 {@code agent:tool-cache:<工具>:<参数摘要>:<scope>:<版本>} 这一个普通键，
 * 不再在键后拼来源根摘要：命中与未命中都走同一个键；升级前写在
 * {@code ...:prompt-root:<摘要>} 下的旧条目查不到，按未命中处理并回源真实工具调用，
 * 新写入的缓存载荷也不再带来源字段。</p>
 */
class ToolResultCachePlainKeyTest {

    private static final String TOOL = "searchStock";
    private static final Map<String, Object> PARAMS = Map.of("keyword", "abc");
    private static final String SCOPE = "user:u1";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, String> redisValues = new HashMap<>();

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private ToolOutputCompactionService compactionService;
    private ToolResultCacheService service;
    private SimpleMeterRegistry meterRegistry;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        AgentContext.clear();
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenAnswer(call -> redisValues.get(call.getArgument(0)));
        doAnswer(call -> {
            redisValues.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(valueOperations).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));

        compactionService = mock(ToolOutputCompactionService.class);
        when(compactionService.compact(anyString(), anyString(), anyString())).thenAnswer(call -> {
            String output = call.getArgument(1);
            return ToolOutputCompactionService.CompactionResult.builder()
                    .modelOutput(output)
                    .cacheTemplate(output)
                    .observabilityOutput(output)
                    .compactionApplied(false)
                    .build();
        });
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());

        meterRegistry = new SimpleMeterRegistry();
        service = new ToolResultCacheService(redisTemplate, objectMapper, localConfigLoader,
                compactionService, meterRegistry);
        service.init();
        ReflectionTestUtils.setField(service, "defaultVersion", "v1");
        ReflectionTestUtils.setField(service, "defaultSearchTtlSeconds", 3600);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        meterRegistry.close();
    }

    @Test
    void firstCallMissesAndSecondCallHitsUnderThePlainKey() throws Exception {
        String resultJson = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{\"value\":\"fresh\"}}";
        AtomicInteger loaderCalls = new AtomicInteger();
        Supplier<ToolResultCacheService.ToolExecutionOutcome> loader = () -> {
            loaderCalls.incrementAndGet();
            return ToolResultCacheService.ToolExecutionOutcome.builder()
                    .result(resultJson).success(true).durationMs(3L).build();
        };

        ToolResultCacheService.CachedToolCallResult first =
                service.executeWithCache(TOOL, PARAMS, SCOPE, loader);
        assertThat(first.getCacheMeta().isHit()).as("第一次没有缓存，按未命中处理").isFalse();
        assertThat(loaderCalls.get()).isEqualTo(1);

        ArgumentCaptor<String> writtenKey = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(writtenKey.capture(), anyString(), eq(3600L), eq(TimeUnit.SECONDS));
        assertThat(writtenKey.getValue())
                .as("写入的键就是普通缓存键，不再拼来源根摘要")
                .doesNotContain(":prompt-root:")
                .contains(":user:u1");
        String storedPayload = redisValues.get(writtenKey.getValue());
        assertThat(storedPayload)
                .as("缓存载荷不再保存来源字段")
                .doesNotContain("SourceJson")
                .doesNotContain("rootSelectionDigest")
                .doesNotContain("promptSource");

        ToolResultCacheService.CachedToolCallResult second =
                service.executeWithCache(TOOL, PARAMS, SCOPE, loader);
        assertThat(second.getCacheMeta().isHit()).as("第二次命中同一个普通键").isTrue();
        assertThat(second.getCacheMeta().getKey()).isEqualTo(writtenKey.getValue());
        assertThat(second.getResult()).isEqualTo(resultJson);
        assertThat(loaderCalls.get()).as("命中后不再回源").isEqualTo(1);
    }

    @Test
    void legacyPromptRootEntryIsInvisibleAndTreatedAsMiss() throws Exception {
        // 先用一次失败结果取得普通键（失败结果不写缓存），再把旧条目只放在来源根键下。
        String probeFailure = "{\"ok\":false,\"tool\":\"searchStock\",\"data\":{},"
                + "\"error\":{\"code\":\"probe\",\"message\":\"probe\",\"details\":{}}}";
        ToolResultCacheService.CachedToolCallResult probe = service.executeWithCache(TOOL, PARAMS, SCOPE,
                () -> ToolResultCacheService.ToolExecutionOutcome.builder()
                        .result(probeFailure).success(false).durationMs(1L).build());
        String plainKey = probe.getCacheMeta().getKey();
        assertThat(plainKey).isNotBlank();
        String legacyKey = plainKey + ":prompt-root:legacy-root-digest";
        redisValues.put(legacyKey, legacyPromptRootPayload());

        String freshJson = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{\"value\":\"fresh\"}}";
        AtomicInteger loaderCalls = new AtomicInteger();
        ToolResultCacheService.CachedToolCallResult result = service.executeWithCache(TOOL, PARAMS, SCOPE,
                () -> {
                    loaderCalls.incrementAndGet();
                    return ToolResultCacheService.ToolExecutionOutcome.builder()
                            .result(freshJson).success(true).durationMs(3L).build();
                });

        assertThat(loaderCalls.get()).as("旧来源根键查不到，按未命中回源").isEqualTo(1);
        assertThat(result.getCacheMeta().isHit()).isFalse();
        assertThat(result.getResult()).isEqualTo(freshJson).doesNotContain("legacy");

        ArgumentCaptor<String> readKeys = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, atLeast(2)).get(readKeys.capture());
        assertThat(readKeys.getAllValues())
                .as("新代码只读普通键，不会去读旧的来源根键")
                .allMatch(plainKey::equals);

        ArgumentCaptor<String> writtenKeys = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, atLeast(1)).set(writtenKeys.capture(), anyString(), anyLong(),
                eq(TimeUnit.SECONDS));
        assertThat(writtenKeys.getAllValues()).containsOnly(plainKey);
    }

    private String legacyPromptRootPayload() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("result", "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{\"value\":\"legacy\"}}");
        payload.put("originalDurationMs", 5);
        payload.put("cachedAtMillis", 1);
        payload.put("compactionApplied", false);
        payload.put("resultSourceJson", "{\"origin\":\"RUNTIME_DATA\",\"sources\":[]}");
        payload.put("observabilitySourceJson", "{\"origin\":\"RUNTIME_DATA\",\"sources\":[]}");
        payload.put("rawSourceJson", "{\"origin\":\"RUNTIME_DATA\",\"sources\":[]}");
        payload.put("rootSelectionDigest", "legacy-root-digest");
        return objectMapper.writeValueAsString(payload);
    }
}
