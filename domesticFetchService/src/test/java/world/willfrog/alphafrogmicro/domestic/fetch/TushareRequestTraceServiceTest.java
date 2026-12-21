package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TushareRequestTraceServiceTest {

    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> mockRedis(StringRedisTemplate redis) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        return ops;
    }

    @Test
    void recordsRedactedRequestsAndPersistsWithConfiguredTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockRedis(redis);
        AdminFetchSettings settings = FetchTestSupport.settingsWithDebug(7, 10, 10000);
        AdminFetchConfig config = FetchTestSupport.configReturning(settings);
        TushareRequestTraceService service = new TushareRequestTraceService(redis, config);

        service.start("task-1");
        service.record("{\"token\":\"secret-abc\",\"api_name\":\"daily\",\"params\":{\"ts_code\":\"000001.SZ\"}}");
        service.persistOnFailure("task-1");

        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("fetch:task:debug:task-1"), valueCaptor.capture(), eq(7L), eq(TimeUnit.HOURS));
        String stored = valueCaptor.getValue();
        assertFalse(stored.contains("secret-abc"));
        assertTrue(stored.contains("***"));
        assertTrue(stored.contains("daily"));
        service.clear();
    }

    @Test
    void stopsCollectingAfterMaxEntriesFirstComeFirstStop() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockRedis(redis);
        AdminFetchSettings settings = FetchTestSupport.settingsWithDebug(12, 2, 100000);
        TushareRequestTraceService service = new TushareRequestTraceService(redis, FetchTestSupport.configReturning(settings));

        service.start("task-2");
        service.record("{\"n\":1}");
        service.record("{\"n\":2}");
        service.record("{\"n\":3}");
        service.persistOnFailure("task-2");

        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("fetch:task:debug:task-2"), valueCaptor.capture(), eq(12L), eq(TimeUnit.HOURS));
        String stored = valueCaptor.getValue();
        assertTrue(stored.contains("\\\"n\\\":1"));
        assertTrue(stored.contains("\\\"n\\\":2"));
        assertFalse(stored.contains("\\\"n\\\":3"));
        service.clear();
    }

    @Test
    void stopsCollectingWhenByteLimitWouldBeExceeded() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockRedis(redis);
        AdminFetchSettings settings = FetchTestSupport.settingsWithDebug(12, 100, 20);
        TushareRequestTraceService service = new TushareRequestTraceService(redis, FetchTestSupport.configReturning(settings));

        service.start("task-3");
        service.record("{\"payload\":\"" + "x".repeat(100) + "\"}");
        service.persistOnFailure("task-3");

        verify(ops, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        service.clear();
    }

    @Test
    void collectedEntriesKeepWriteTimeSettingsEvenIfConfigChangesLater() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockRedis(redis);
        AdminFetchSettings first = FetchTestSupport.settingsWithDebug(5, 10, 10000);
        AdminFetchSettings second = FetchTestSupport.settingsWithDebug(9, 10, 10000);
        AdminFetchConfig config = mock(AdminFetchConfig.class);
        when(config.current()).thenReturn(first, first, second);
        TushareRequestTraceService service = new TushareRequestTraceService(redis, config);

        service.start("task-4");
        service.record("{\"a\":1}");
        service.record("{\"a\":2}");
        service.persistOnFailure("task-4");

        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("fetch:task:debug:task-4"), valueCaptor.capture(), eq(9L), eq(TimeUnit.HOURS));
        // 收集时已按第一份配置（条数上限 10）记下 2 条，TTL 取持久化时的当前配置 9 小时
        assertEquals(2, com.alibaba.fastjson.JSON.parseArray(valueCaptor.getValue()).size());
        service.clear();
    }
}
