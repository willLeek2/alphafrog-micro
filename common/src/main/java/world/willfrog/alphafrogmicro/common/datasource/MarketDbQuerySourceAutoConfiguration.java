package world.willfrog.alphafrogmicro.common.datasource;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;

/**
 * 行情库查询连接选择的装配：无论行情只读开关是否打开都提供选择器。
 * 主库用名为 dataSource 的 {@link DataSource}；专用只读连接来自
 * {@link MarketReadDataSourceHolder}，不作为第二个 {@link DataSource} 注册。
 */
@AutoConfiguration(after = {DataSourceAutoConfiguration.class, MarketReadAutoConfiguration.class})
@ConditionalOnClass(HikariDataSource.class)
public class MarketDbQuerySourceAutoConfiguration {

    @Bean
    public MarketDbQuerySourceSelector marketDbQuerySourceSelector(
            @Qualifier("dataSource") ObjectProvider<DataSource> mainDataSource,
            ObjectProvider<MarketReadDataSourceHolder> marketReadHolder,
            @Value("${alphafrog.market-read.enabled:false}") boolean marketReadEnabled) {
        MarketReadDataSourceHolder holder = marketReadHolder.getIfAvailable();
        return new MarketDbQuerySourceSelector(
                mainDataSource.getIfAvailable(),
                holder == null ? null : holder.dataSource(),
                marketReadEnabled);
    }
}
