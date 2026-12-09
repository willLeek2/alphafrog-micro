package world.willfrog.alphafrogmicro.common.datasource;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

class MarketDbQuerySourceAutoConfigurationTest {

    private static final String[] MARKET_READ_ON = {
            "alphafrog.market-read.enabled=true",
            "alphafrog.datasource.market-read.url=jdbc:postgresql://127.0.0.1:5432/alphafrog",
            "alphafrog.datasource.market-read.username=afobserve_ro",
            "alphafrog.datasource.market-read.password=secret",
            "alphafrog.datasource.market-read.hikari.initialization-fail-timeout=-1"
    };

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        MainDataSourceConfig.class,
                        MarketReadAutoConfiguration.class,
                        MarketDbQuerySourceAutoConfiguration.class);
    }

    @Test
    void marketReadEnabled_withMainAndMarketDataSources_shouldStart() {
        runner().withPropertyValues(MARKET_READ_ON).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(MarketDbQuerySourceSelector.class);
            assertThat(ctx.getBean(MarketDbQuerySourceSelector.class).available()).isTrue();
            assertThat(ctx.getBeansOfType(DataSource.class)).containsOnlyKeys("dataSource");
        });
    }

    @Test
    void marketReadDisabled_shouldStartWithSelectorUnavailable() {
        runner().withPropertyValues("alphafrog.market-read.enabled=false").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(MarketDbQuerySourceSelector.class);
            assertThat(ctx.getBean(MarketDbQuerySourceSelector.class).available()).isFalse();
            assertThat(ctx.getBeansOfType(DataSource.class)).hasSize(1);
        });
    }

    @Test
    void marketReadEnabled_shouldKeepSingleDataSourceForUnqualifiedConsumers() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        MarketReadAutoConfiguration.class,
                        MarketDbQuerySourceAutoConfiguration.class))
                .withUserConfiguration(MainDataSourceConfig.class, UnqualifiedDataSourceConsumerConfig.class)
                .withPropertyValues(MARKET_READ_ON)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(DataSource.class)).hasSize(1);
                    assertThat(ctx.getBean(DataSource.class)).isSameAs(ctx.getBean("dataSource"));
                    assertThat(ctx).hasSingleBean(UnqualifiedDataSourceConsumer.class);
                    assertThat(ctx.getBean(UnqualifiedDataSourceConsumer.class).dataSource())
                            .isSameAs(ctx.getBean("dataSource"));
                    assertThat(ctx).hasSingleBean(PlatformTransactionManager.class);
                    assertThat(ctx.getBean(MarketDbQuerySourceSelector.class).available()).isTrue();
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

    @Configuration
    static class UnqualifiedDataSourceConsumerConfig {
        @Bean
        UnqualifiedDataSourceConsumer unqualifiedDataSourceConsumer(DataSource dataSource) {
            return new UnqualifiedDataSourceConsumer(dataSource);
        }
    }

    static final class UnqualifiedDataSourceConsumer {
        private final DataSource dataSource;

        UnqualifiedDataSourceConsumer(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        DataSource dataSource() {
            return dataSource;
        }
    }
}
