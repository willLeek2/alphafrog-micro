package world.willfrog.alphafrogmicro.common.datasource;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

class MarketDbQuerySourceAutoConfigurationTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        MainDataSourceConfig.class,
                        MarketReadAutoConfiguration.class,
                        MarketDbQuerySourceAutoConfiguration.class);
    }

    @Test
    void marketReadEnabled_withMainAndMarketDataSources_shouldStart() {
        runner().withPropertyValues(
                "alphafrog.market-read.enabled=true",
                "alphafrog.datasource.market-read.url=jdbc:postgresql://127.0.0.1:5432/alphafrog",
                "alphafrog.datasource.market-read.username=afobserve_ro",
                "alphafrog.datasource.market-read.password=secret",
                "alphafrog.datasource.market-read.hikari.initialization-fail-timeout=-1"
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(MarketDbQuerySourceSelector.class);
            MarketDbQuerySourceSelector selector = ctx.getBean(MarketDbQuerySourceSelector.class);
            assertThat(selector.available()).isTrue();
        });
    }

    @Test
    void marketReadDisabled_shouldStartWithSelectorUnavailable() {
        runner().withPropertyValues("alphafrog.market-read.enabled=false").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(MarketDbQuerySourceSelector.class);
            assertThat(ctx.getBean(MarketDbQuerySourceSelector.class).available()).isFalse();
        });
    }

    @Configuration
    static class MainDataSourceConfig {
        @Bean(name = "dataSource")
        DataSource dataSource() {
            HikariDataSource dataSource = new HikariDataSource();
            dataSource.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/unused");
            dataSource.setUsername("unused");
            dataSource.setPassword("unused");
            dataSource.setInitializationFailTimeout(-1);
            return dataSource;
        }
    }
}
