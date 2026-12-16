package world.willfrog.externalinfo.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库独立数据源装配验证：不连真库，主数据源用 Hikari 懒启动（取连接前不会发起连接）。
 */
class RagDataSourceConfigurationTest {

    private static final String[] MAIN_DATASOURCE = {
            "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/maindb",
            "spring.datasource.username=main_user",
            "spring.datasource.password=main_password"
    };

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        JdbcTemplateAutoConfiguration.class))
                // 自定义配置类必须作为用户配置注册：用户配置先于自动配置处理，
                // JdbcTemplateAutoConfiguration 才能按"已有 JdbcOperations 对象"正确回退
                .withUserConfiguration(RagDataSourceConfiguration.class);
    }

    @Test
    void ragConfigured_shouldUseDedicatedHikariPoolForRagJdbcTemplate() {
        runner()
                .withPropertyValues(MAIN_DATASOURCE)
                .withPropertyValues(
                        "alphafrog.datasource.rag.host=10.20.0.8",
                        "alphafrog.datasource.rag.port=5433",
                        "alphafrog.datasource.rag.database=alphafrog_rag",
                        "alphafrog.datasource.rag.user=rag_user",
                        "alphafrog.datasource.rag.password=rag_password")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();

                    // ragJdbcTemplate 绑定 holder 里独立的 Hikari 池，jdbcUrl 与账号正确
                    JdbcTemplate ragJdbc = ctx.getBean("ragJdbcTemplate", JdbcTemplate.class);
                    HikariDataSource ragPool = (HikariDataSource) ragJdbc.getDataSource();
                    assertThat(ragPool.getJdbcUrl())
                            .isEqualTo("jdbc:postgresql://10.20.0.8:5433/alphafrog_rag");
                    assertThat(ragPool.getUsername()).isEqualTo("rag_user");

                    // 主数据源只有一个，独立连接池没有注册成 DataSource 类型的对象
                    Map<String, DataSource> dataSources = ctx.getBeansOfType(DataSource.class);
                    assertThat(dataSources).containsOnlyKeys("dataSource");
                    assertThat(ragJdbc.getDataSource()).isNotSameAs(ctx.getBean("dataSource", DataSource.class));

                    // 主库 JdbcTemplate 仍是按类型注入的唯一主候选
                    assertThat(ctx.getBean(JdbcTemplate.class))
                            .isSameAs(ctx.getBean("jdbcTemplate", JdbcTemplate.class));
                    assertThat(ctx.getBeansOfType(JdbcTemplate.class)).containsOnlyKeys(
                            "jdbcTemplate", "ragJdbcTemplate");
                });
    }

    @Test
    void ragNotConfigured_shouldFallBackToMainDataSourceWithoutNewPool() {
        runner()
                .withPropertyValues(MAIN_DATASOURCE)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    JdbcTemplate ragJdbc = ctx.getBean("ragJdbcTemplate", JdbcTemplate.class);
                    assertThat(ragJdbc.getDataSource())
                            .isSameAs(ctx.getBean("dataSource", DataSource.class));
                    assertThat(ctx.getBeansOfType(DataSource.class)).containsOnlyKeys("dataSource");
                    assertThat(ctx.getBean("ragDataSourceHolder", RagDataSourceHolder.class).hasDataSource())
                            .isFalse();
                });
    }

    @Test
    void ragHostWithoutUser_shouldFailStartupAndNameTheMissingKey() {
        runner()
                .withPropertyValues(MAIN_DATASOURCE)
                .withPropertyValues("alphafrog.datasource.rag.host=10.20.0.8")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    Throwable failure = ctx.getStartupFailure();
                    boolean namedMissingKey = false;
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        if (cause instanceof IllegalStateException
                                && String.valueOf(cause.getMessage()).contains("alphafrog.datasource.rag.user")) {
                            namedMissingKey = true;
                            break;
                        }
                    }
                    assertThat(namedMissingKey).as("启动失败原因应写明缺少 alphafrog.datasource.rag.user").isTrue();
                });
    }

    @Test
    void ragHostWithoutPassword_shouldFailStartupAndNameTheMissingKey() {
        runner()
                .withPropertyValues(MAIN_DATASOURCE)
                .withPropertyValues(
                        "alphafrog.datasource.rag.host=10.20.0.8",
                        "alphafrog.datasource.rag.user=rag_user")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    Throwable failure = ctx.getStartupFailure();
                    boolean namedMissingKey = false;
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        if (cause instanceof IllegalStateException
                                && String.valueOf(cause.getMessage()).contains("alphafrog.datasource.rag.password")) {
                            namedMissingKey = true;
                            break;
                        }
                    }
                    assertThat(namedMissingKey).as("启动失败原因应写明缺少 alphafrog.datasource.rag.password").isTrue();
                });
    }
}
