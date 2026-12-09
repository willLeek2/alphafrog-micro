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
 * 主库与专用只读连接都用 ObjectProvider 注入，允许其中一边在当前环境缺席。
 */
@AutoConfiguration(after = {DataSourceAutoConfiguration.class, MarketReadAutoConfiguration.class})
@ConditionalOnClass(HikariDataSource.class)
public class MarketDbQuerySourceAutoConfiguration {

    @Bean
    public MarketDbQuerySourceSelector marketDbQuerySourceSelector(
            @Qualifier("dataSource") ObjectProvider<DataSource> mainDataSource,
            @Qualifier(MarketReadAutoConfiguration.DATA_SOURCE_BEAN_NAME)
            ObjectProvider<DataSource> marketReadDataSource,
            @Value("${alphafrog.market-read.enabled:false}") boolean marketReadEnabled) {
        // 主库必须按 bean 名 dataSource 注入。行情只读打开后容器里同时有
        // dataSource 与 marketReadDataSource 两个 DataSource；不带限定时
        // getIfAvailable() 会因找不到唯一 bean 让应用启动失败。
        return new MarketDbQuerySourceSelector(
                mainDataSource.getIfAvailable(),
                marketReadDataSource.getIfAvailable(),
                marketReadEnabled);
    }
}
