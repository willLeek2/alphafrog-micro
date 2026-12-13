package world.willfrog.alphafrogmicro.asset.onexchange.dao;

import org.junit.Test;
import org.springframework.cache.annotation.Cacheable;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;

import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;

/**
 * 缓存键空间隔离的防回归测试。
 *
 * 旧 domesticStockService 与新服务共用同一个 Redis 库，但缓存的 Java 类包名不同：
 * 旧服务是 common.pojo.domestic.*，新服务是 market.persistence.pojo.onexchange.*。
 * 只要两边缓存名相同，就会读到对方写的键并在 JSON 反序列化时因找不到类名抛异常
 * （泳道实测中表现为股票详情接口 500）。新服务必须使用 V2 缓存名，任何人改回旧名
 * 都会让本测试失败。
 */
public class StockCacheNamespaceTest {

    @Test
    public void stockInfoQueriesUseV2CacheNamespace() throws Exception {
        assertCacheName(
                StockInfoDao.class.getMethod("getStockInfoByTsCode", String.class, int.class, int.class),
                "stockInfoCacheV2", "stockInfoCacheManager");
        assertCacheName(
                StockInfoDao.class.getMethod("searchStockInfoByTsCodeLike", String.class, int.class, int.class),
                "stockInfoCacheV2", "stockInfoCacheManager");
    }

    @Test
    public void stockDailyQueryUsesV2CacheNamespace() throws Exception {
        assertCacheName(
                StockQuoteDao.class.getMethod(
                        "getStockDailyByTsCodeAndDateRange", String.class, long.class, long.class),
                "stockDailyCacheV2", "stockDailyCacheManager");
    }

    private static void assertCacheName(Method method, String expectedCacheName, String expectedCacheManager) {
        Cacheable cacheable = method.getAnnotation(Cacheable.class);
        assertEquals("@Cacheable 缓存名必须是 " + expectedCacheName + "，否则会与旧服务互读 Redis 键",
                expectedCacheName, String.join(",", cacheable.value()));
        assertEquals("@Cacheable 的 CacheManager Bean 名保持旧值",
                expectedCacheManager, cacheable.cacheManager());
    }
}
