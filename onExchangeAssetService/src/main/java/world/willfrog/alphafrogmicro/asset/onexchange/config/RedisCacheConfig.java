package world.willfrog.alphafrogmicro.asset.onexchange.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

/**
 * 场内资产服务的 Redis 缓存配置。
 *
 * market-persistence 里的 StockInfoDao / StockQuoteDao 查询方法上标了 @Cacheable
 * （使用的 cacheManager 分别是 stockInfoCacheManager 和 stockDailyCacheManager）。
 * 这些注解只有在运行 DAO 的服务里存在同名 CacheManager Bean 时才会生效；缺 Bean 时
 * Spring 不会报错，查询会静默绕过缓存。场内资产服务直接查股票信息表和股票日线表，
 * 所以把原 domesticStockService 的这份配置搬到本服务，Bean 名和过期时间保持原样。
 *
 * 缓存名说明：旧 domesticStockService 与新服务共用同一个 Redis 库，但缓存值里的
 * Java 类名不同（旧服务是 common.pojo.domestic.*，新服务是 market.persistence.pojo.onexchange.*）。
 * 两边若继续用同一个缓存名（stockInfoCache / stockDailyCache），会读到对方写入的键，
 * JSON 反序列化时因找不到类名抛异常，接口表现为 500。新服务统一用
 * stockInfoCacheV2 / stockDailyCacheV2，Redis 键前缀随之隔离；旧键最多 24 小时
 * 自然过期，切换和回滚都不需要手工删除。CacheManager Bean 名与 TTL 保持旧值不变。
 */
@Configuration
@EnableCaching
public class RedisCacheConfig {

    private final ObjectMapper objectMapper;

    public RedisCacheConfig(ObjectProvider<ObjectMapper> objectMapperProvider) {
        // 本服务没有引入 spring-web，Spring Boot 的 ObjectMapper 自动配置不会生效。
        // 旧 domesticStockService 的 RedisConfig 自带一个注册了 JavaTimeModule 的
        // ObjectMapper，这里按同样配置兜底；容器里已有 ObjectMapper 时优先用它。
        ObjectMapper baseMapper = objectMapperProvider.getIfAvailable(() -> {
            ObjectMapper mapper = new ObjectMapper();
            mapper.registerModule(new JavaTimeModule());
            mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            return mapper;
        });
        // 复制一份再改，避免影响容器里的全局 ObjectMapper。
        this.objectMapper = baseMapper.copy();
        this.objectMapper.activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY);
    }

    private RedisCacheConfiguration createCacheConfiguration(Duration ttl) {
        return RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(ttl)
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(new GenericJackson2JsonRedisSerializer(objectMapper)))
                .disableCachingNullValues();
    }

    @Primary
    @Bean
    public CacheManager stockInfoCacheManager(RedisConnectionFactory redisConnectionFactory) {
        RedisCacheConfiguration cacheConfiguration = createCacheConfiguration(Duration.ofHours(24));
        return RedisCacheManager.builder(redisConnectionFactory)
                .cacheDefaults(cacheConfiguration)
                .transactionAware()
                .build();
    }

    @Bean
    public CacheManager stockDailyCacheManager(RedisConnectionFactory redisConnectionFactory) {
        // 旧实现写的是 Duration.ofMinutes(24 * 60)，等价于 24 小时，这里保持原写法。
        RedisCacheConfiguration cacheConfiguration = createCacheConfiguration(Duration.ofMinutes(24 * 60));
        return RedisCacheManager.builder(redisConnectionFactory)
                .cacheDefaults(cacheConfiguration)
                .transactionAware()
                .build();
    }
}
