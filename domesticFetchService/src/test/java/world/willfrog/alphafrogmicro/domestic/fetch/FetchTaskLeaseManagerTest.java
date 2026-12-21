package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import world.willfrog.alphafrogmicro.domestic.fetch.config.FetchJobsConfig;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FetchTaskLeaseManagerTest {

    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> mockOps(StringRedisTemplate redis) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        return ops;
    }

    private FetchJobsConfig jobsConfig() {
        FetchJobsConfig config = mock(FetchJobsConfig.class);
        when(config.getInstanceId()).thenReturn("fetch-worker-1");
        return config;
    }

    @Test
    void instanceIdHasRandomSuffixAndLeaseKeyFormat() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());
        assertTrue(manager.getInstanceId().matches("fetch-worker-1#[0-9a-f]{8}"), manager.getInstanceId());
        assertEquals("fetch:task:lease:task-1", manager.leaseKey("task-1"));
        assertEquals("fetch:task:cancel:task-1", manager.cancelKey("task-1"));
    }

    @Test
    void writeLeaseStoresJsonValueWithPxTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockOps(redis);
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());

        long expiresAt = manager.writeLease("task-1", "attempt-1", 2, 30);
        assertTrue(expiresAt > System.currentTimeMillis());

        org.mockito.ArgumentCaptor<String> valueCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("fetch:task:lease:task-1"), valueCaptor.capture(), eq(30000L), eq(TimeUnit.MILLISECONDS));
        JSONObject json = JSONObject.parseObject(valueCaptor.getValue());
        assertEquals(manager.getInstanceId(), json.getString("instanceId"));
        assertEquals(expiresAt, json.getLongValue("expiresAt"));
        assertEquals("attempt-1", json.getString("attemptUuid"));
        assertEquals(2, json.getInteger("attemptNo"));
    }

    @Test
    void writeLeaseReturnsMinusOneWhenRedisFails() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockOps(redis);
        doThrow(new RuntimeException("redis down")).when(ops).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());
        assertEquals(-1L, manager.writeLease("task-1", "attempt-1", 1, 30));
    }

    @Test
    void renewLeaseDistinguishesNotOwnedFromRedisError() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());

        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);
        long renewed = manager.renewLease("task-1", "attempt-1", 1, 30);
        assertTrue(renewed > System.currentTimeMillis());

        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(0L);
        assertEquals(-1L, manager.renewLease("task-1", "attempt-1", 1, 30));

        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis down"));
        assertEquals(FetchTaskLeaseManager.RENEW_FAILED_REDIS_ERROR,
                manager.renewLease("task-1", "attempt-1", 1, 30));
    }

    @Test
    void readCancelFlagNormalizesValuesAndSwallowsErrors() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockOps(redis);
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());

        when(ops.get("fetch:task:cancel:task-1")).thenReturn("FORCE");
        assertEquals("FORCE", manager.readCancelFlag("task-1"));
        when(ops.get("fetch:task:cancel:task-1")).thenReturn("GRACEFUL");
        assertEquals("GRACEFUL", manager.readCancelFlag("task-1"));
        when(ops.get("fetch:task:cancel:task-1")).thenReturn("whatever");
        assertEquals("GRACEFUL", manager.readCancelFlag("task-1"));
        when(ops.get("fetch:task:cancel:task-1")).thenReturn(null);
        assertNull(manager.readCancelFlag("task-1"));
        when(ops.get("fetch:task:cancel:task-1")).thenThrow(new RuntimeException("redis down"));
        assertNull(manager.readCancelFlag("task-1"));
    }

    @Test
    void readLeaseParsesStoredJson() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockOps(redis);
        FetchTaskLeaseManager manager = new FetchTaskLeaseManager(redis, jobsConfig());
        when(ops.get("fetch:task:lease:task-1")).thenReturn(
                "{\"instanceId\":\"w#abcd1234\",\"expiresAt\":123456,\"attemptUuid\":\"a-1\",\"attemptNo\":3}");

        FetchTaskLeaseManager.LeaseInfo info = manager.readLease("task-1");
        assertNotNull(info);
        assertEquals("w#abcd1234", info.instanceId());
        assertEquals(123456L, info.expiresAt());
        assertEquals("a-1", info.attemptUuid());
        assertEquals(3, info.attemptNo());
    }
}
