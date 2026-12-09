package world.willfrog.externalinfo.search.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchBackendMeta;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchCitation;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchHit;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.retrieval.EmbeddingApiClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class HotKeywordCacheServiceTest {

    @SuppressWarnings({"rawtypes", "unchecked"})
    private HotKeywordCacheService newService(StringRedisTemplate redisTemplate,
                                              EmbeddingApiClient embeddingApiClient,
                                              int minQueryCount,
                                              int minUniqueRuns,
                                              int minUniqueUsers) {
        return new HotKeywordCacheService(redisTemplate, new ObjectMapper(), new AnswerAggregator(),
                embeddingApiClient, minQueryCount, minUniqueRuns, minUniqueUsers);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test
    void findCluster_shouldHitByNormalizedTextWithoutRemoteEmbedding() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations valueOps = mock(ValueOperations.class);
        HashOperations hashOps = mock(HashOperations.class);
        SetOperations setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(redisTemplate.getExpire(anyString(), any(TimeUnit.class))).thenReturn(120L);

        EmbeddingApiClient embeddingApiClient = mock(EmbeddingApiClient.class);
        when(embeddingApiClient.embed("MOUTAI 去年新闻")).thenReturn(List.of(1f, 0f));
        HotKeywordCacheService service = newService(redisTemplate, embeddingApiClient, 3, 2, 2);

        AtomicReference<String> payload = new AtomicReference<>();
        AtomicInteger getCount = new AtomicInteger();
        when(hashOps.get(anyString(), eq("payload"))).thenAnswer(inv -> getCount.getAndIncrement() == 0 ? null : payload.get());
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);

        service.writeCluster("intent=news|slots=asset=茅台|time_bucket=2025全年",
                "查{asset}{time_range}新闻",
                "查{asset}{time_range}新闻",
                "MOUTAI 去年新闻",
                "news",
                WebSearchResponse.newBuilder()
                        .setResultOrigin(world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA)
                        .setOk(true)
                        .addHits(WebSearchHit.newBuilder().setTitle("t").setUrl("https://example.com").setSnippet("s").build())
                        .addCitations(WebSearchCitation.newBuilder().setIndex(1).setUrl("https://example.com").setTitle("t").build())
                        .setBackendMeta(WebSearchBackendMeta.newBuilder().setBackend("exa").setModelOrStrength("fast").build())
                        .setAnswer("answer")
                        .setCanonicalQuery("查{asset}{time_range}新闻")
                        .setSlotSignature("asset=茅台|time_range=2025全年|numeric=|market=")
                        .setResultHash("hash")
                        .build(),
                3600);

        verify(hashOps).put(anyString(), eq("payload"), payloadCaptor.capture());
        payload.set(String.valueOf(payloadCaptor.getValue()));

        // 写入完成后清掉写入路径的远程调用记录，命中路径不应再触发任何远程词向量调用
        clearInvocations(embeddingApiClient);

        // 大小写与首尾/重复空白不同，归一化后与写入文本一致，应命中
        HotKeywordCacheService.HotKeywordCacheResult hit = service.findCluster(
                "intent=news|slots=asset=茅台|time_bucket=2025全年", "  moutai   去年新闻  ");

        assertNotNull(hit);
        assertTrue(hit.hit());
        assertEquals("answer", hit.response().getAnswer());
        assertEquals("https://example.com", hit.response().getHits(0).getUrl());
        assertEquals("hash", hit.response().getResultHash());
        verifyNoInteractions(embeddingApiClient);

        // 文本实质不同时应不命中，且同样不触发远程调用
        assertNull(service.findCluster("intent=news|slots=asset=茅台|time_bucket=2025全年", "茅台去年财报"));
        verifyNoInteractions(embeddingApiClient);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test
    void shouldFormHotCluster_requiresAllThreeWindowThresholds() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations valueOps = mock(ValueOperations.class);
        SetOperations setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);

        EmbeddingApiClient embeddingApiClient = mock(EmbeddingApiClient.class);
        // 默认阈值 3/2/2
        HotKeywordCacheService service = newService(redisTemplate, embeddingApiClient, 3, 2, 2);

        String cacheKey = "intent=news|slots=asset=茅台";
        stubWindow(valueOps, setOps, cacheKey, 3, 2L, 2L);
        // 全站窗口计数缺失也不影响判定，因为写入只看三项窗口指标。
        assertTrue(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 2, 2L, 2L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 3, 1L, 2L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 3, 2L, 1L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test
    void shouldFormHotCluster_honorsConfiguredThresholds() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations valueOps = mock(ValueOperations.class);
        SetOperations setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);

        EmbeddingApiClient embeddingApiClient = mock(EmbeddingApiClient.class);
        // 运行时配置覆盖为 5/3/4
        HotKeywordCacheService service = newService(redisTemplate, embeddingApiClient, 5, 3, 4);

        String cacheKey = "intent=news|slots=asset=茅台";
        stubWindow(valueOps, setOps, cacheKey, 4, 3L, 4L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 5, 2L, 4L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 5, 3L, 3L);
        assertFalse(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));

        stubWindow(valueOps, setOps, cacheKey, 5, 3L, 4L);
        assertTrue(service.shouldFormHotCluster(cacheKey, "茅台新闻", "run-1", "user-1"));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void stubWindow(ValueOperations valueOps, SetOperations setOps, String cacheKey,
                            int queryCount, Long runSize, Long userSize) {
        String keyHash = sha256Hex(cacheKey);
        when(valueOps.get(argThat((String k) -> k != null && k.equals("externalinfo:hot-window:" + keyHash + ":count"))))
                .thenReturn(String.valueOf(queryCount));
        when(setOps.size("externalinfo:hot-window:" + keyHash + ":runs")).thenReturn(runSize);
        when(setOps.size("externalinfo:hot-window:" + keyHash + ":users")).thenReturn(userSize);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
