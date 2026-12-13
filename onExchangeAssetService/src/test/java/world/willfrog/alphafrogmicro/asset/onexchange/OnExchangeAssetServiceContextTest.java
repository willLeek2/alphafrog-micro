package world.willfrog.alphafrogmicro.asset.onexchange;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.test.context.junit4.SpringRunner;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.DomesticIndexServiceCompatImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.DomesticListedAssetServiceCompatImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.DomesticStockServiceCompatImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.OnExchangeAssetCoreServiceImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.OnExchangeIndexCalendarServiceImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.dubbo.OnExchangeStockExtraServiceImpl;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.OnExchangeMeiliSyncCoordinator;

import java.time.Duration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 合并后的 application.yml 与 Spring 装配的启动冒烟测试（代码关第 5 项）：
 *
 * 不连真实 Nacos / PostgreSQL / MeiliSearch，只用 application.yml 本身 + 测试属性覆盖，
 * 验证合并后的服务能完整装配新旧六个 @DubboService 与 Meili 协调器。
 * 这样在没有测试环境的机器上也能证明「合并不冲突、Bean 不重名、启动路径可达」；
 * 真实注册中心、数据库与端到端调用由 af-beta 泳道验证覆盖。
 *
 * 注意：dubbo.registry.address=N/A 表示不接注册中心、直接在本机起协议（端口随机）；
 * Meili 关闭，避免 ApplicationReadyEvent 去连不存在的引擎。
 */
@RunWith(SpringRunner.class)
@SpringBootTest(
        classes = OnExchangeAssetServiceApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/startup_smoke",
                "spring.datasource.username=smoke",
                "spring.datasource.password=smoke",
                "dubbo.registry.address=N/A",
                "dubbo.registry.register=false",
                "dubbo.protocol.port=-1",
                "dubbo.provider.delay=-1",
                "dubbo.consumer.check=false",
                "dubbo.application.qos-enable=false",
                "advanced.meili-enabled=false",
                "advanced.meili-auto-sync=false"
        })
public class OnExchangeAssetServiceContextTest {

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    public void contextLoadsWithNewAndLegacyDubboServices() {
        assertNotNull(applicationContext.getBean(OnExchangeAssetCoreServiceImpl.class));
        assertNotNull(applicationContext.getBean(OnExchangeStockExtraServiceImpl.class));
        assertNotNull(applicationContext.getBean(OnExchangeIndexCalendarServiceImpl.class));
        assertNotNull(applicationContext.getBean(DomesticStockServiceCompatImpl.class));
        assertNotNull(applicationContext.getBean(DomesticIndexServiceCompatImpl.class));
        assertNotNull(applicationContext.getBean(DomesticListedAssetServiceCompatImpl.class));
        assertNotNull(applicationContext.getBean(OnExchangeMeiliSyncCoordinator.class));
    }

    @Test
    public void mergedApplicationYmlIsEffective() {
        // application.yml 里的 spring.application.name 与 Dubbo application name 都必须是新服务名
        assertTrue("spring.application.name 应为 on-exchange-asset-service",
                "on-exchange-asset-service".equals(
                        applicationContext.getEnvironment().getProperty("spring.application.name")));
        assertTrue("dubbo.application.name 应为 on-exchange-asset-service",
                "on-exchange-asset-service".equals(
                        applicationContext.getEnvironment().getProperty("dubbo.application.name")));
        assertTrue("注册模式必须保持接口级 register-mode=interface",
                "interface".equals(
                        applicationContext.getEnvironment().getProperty("dubbo.application.register-mode")));
        assertTrue("协议必须是 Triple",
                "tri".equals(applicationContext.getEnvironment().getProperty("dubbo.protocol.name")));
    }

    @Test
    public void redisCacheManagersArePresentWithExpectedTtl() {
        // market-persistence 的 StockInfoDao / StockQuoteDao 上的 @Cacheable 指定了这两个
        // cacheManager；Bean 缺失时 Spring 不报错但缓存静默失效，所以启动时就要断言存在。
        CacheManager stockInfoCacheManager = applicationContext.getBean("stockInfoCacheManager", CacheManager.class);
        CacheManager stockDailyCacheManager = applicationContext.getBean("stockDailyCacheManager", CacheManager.class);
        assertNotNull(stockInfoCacheManager);
        assertNotNull(stockDailyCacheManager);

        // 两个缓存的过期时间都是 24 小时（旧配置 stockDailyCacheManager 写的是 Duration.ofMinutes(24 * 60)）。
        // 当前依赖的 spring-data-redis 3.2.3 里 RedisCacheManager 的默认配置是 protected，
        // 所以从它建出的 RedisCache 上读公开的 getCacheConfiguration()，不接触真实 Redis。
        // 配置里开了 transactionAware()，RedisCacheManager 返回的是事务装饰器，先取回目标缓存。
        RedisCache stockInfoCache = unwrapRedisCache(((RedisCacheManager) stockInfoCacheManager)
                .getCache("stockInfoCacheV2"));
        RedisCache stockDailyCache = unwrapRedisCache(((RedisCacheManager) stockDailyCacheManager)
                .getCache("stockDailyCacheV2"));
        assertNotNull(stockInfoCache);
        assertNotNull(stockDailyCache);
        assertEquals(Duration.ofHours(24), stockInfoCache.getCacheConfiguration().getTtl());
        assertEquals(Duration.ofHours(24), stockDailyCache.getCacheConfiguration().getTtl());
    }

    private static RedisCache unwrapRedisCache(Cache cache) {
        Cache target = cache instanceof TransactionAwareCacheDecorator decorator
                ? decorator.getTargetCache()
                : cache;
        return (RedisCache) target;
    }
}
