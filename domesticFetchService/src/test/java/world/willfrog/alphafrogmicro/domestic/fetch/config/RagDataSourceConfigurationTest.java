package world.willfrog.alphafrogmicro.domestic.fetch.config;

import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagAnnouncementDao;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagResearchReportDao;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证知识库独立数据源装配的两条关键口径：
 * 配置了 host 时知识库走独立池且 MyBatis 仍绑主库；没配 host 时不建池、知识库沿用主库。
 * Hikari 无参构造不预先建池，主库连接池也只在首次取连接时启动，
 * 所以这些上下文测试不需要真实数据库。
 */
class RagDataSourceConfigurationTest {

    /** 基座上下文：只有主库数据源与相关自动配置，不带任何 rag 数据源配置。 */
    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withPropertyValues(
                    "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/alphafrog_test",
                    "spring.datasource.username=alphafrog",
                    "spring.datasource.password=alphafrog",
                    "spring.datasource.driver-class-name=org.postgresql.Driver")
            .withUserConfiguration(RagDataSourceConfiguration.class,
                    RagAnnouncementDao.class,
                    RagResearchReportDao.class)
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    JdbcTemplateAutoConfiguration.class,
                    MybatisAutoConfiguration.class));

    /** 在基座上补全 rag 数据源配置。与 baseRunner 分开各建一份，避免属性互相污染。 */
    private final ApplicationContextRunner ragEnabledRunner = baseRunner.withPropertyValues(
            "alphafrog.datasource.rag.host=127.0.0.1",
            "alphafrog.datasource.rag.port=5433",
            "alphafrog.datasource.rag.database=alphafrog_rag_test",
            "alphafrog.datasource.rag.user=alphafrog_rag",
            "alphafrog.datasource.rag.password=alphafrog_rag");

    @Test
    void ragHostConfiguredShouldCreateStandalonePoolAndKeepMybatisOnPrimaryDataSource() {
        ragEnabledRunner.run(context -> {
            assertThat(context).hasBean("ragDataSourceHolder");

            RagDataSourceHolder holder = context.getBean("ragDataSourceHolder", RagDataSourceHolder.class);
            HikariDataSource hikari = holder.hikariDataSource();
            assertThat(hikari.getJdbcUrl()).isEqualTo("jdbc:postgresql://127.0.0.1:5433/alphafrog_rag_test");
            assertThat(hikari.getMaximumPoolSize()).isEqualTo(5);
            assertThat(hikari.getConnectionTimeout()).isEqualTo(3000L);
            assertThat(hikari.getPoolName()).isEqualTo("alphafrog-rag");
            assertThat(hikari.isReadOnly()).isFalse();

            DataSource primaryDataSource = context.getBean(DataSource.class);
            JdbcTemplate primaryJdbcTemplate = context.getBean("jdbcTemplate", JdbcTemplate.class);
            // 按类型取到的是 @Primary 主候选，必须与名为 jdbcTemplate 的主库模板是同一个
            assertThat(context.getBean(JdbcTemplate.class)).isSameAs(primaryJdbcTemplate);
            assertThat(primaryJdbcTemplate.getDataSource()).isSameAs(primaryDataSource);

            // 知识库模板走 holder 里的独立池
            JdbcTemplate ragJdbcTemplate = context.getBean("ragJdbcTemplate", JdbcTemplate.class);
            assertThat(ragJdbcTemplate.getDataSource()).isSameAs(holder.dataSource());

            // MyBatis 的 SqlSessionFactory 仍然绑主库 DataSource
            DataSource mybatisDataSource = context.getBean(SqlSessionFactory.class)
                    .getConfiguration()
                    .getEnvironment()
                    .getDataSource();
            assertThat(mybatisDataSource).isSameAs(primaryDataSource);

            // 两个 DAO 注入的都是名为 ragJdbcTemplate 的模板（@Qualifier 生效）
            Object announcementJdbcTemplate =
                    ReflectionTestUtils.getField(context.getBean(RagAnnouncementDao.class), "jdbcTemplate");
            assertThat(announcementJdbcTemplate).isSameAs(ragJdbcTemplate);
            Object researchReportJdbcTemplate =
                    ReflectionTestUtils.getField(context.getBean(RagResearchReportDao.class), "jdbcTemplate");
            assertThat(researchReportJdbcTemplate).isSameAs(ragJdbcTemplate);
        });
    }

    @Test
    void ragHostMissingShouldNotCreatePoolAndFallBackToPrimaryDataSource() {
        baseRunner.run(context -> {
            assertThat(context).doesNotHaveBean("ragDataSourceHolder");

            DataSource primaryDataSource = context.getBean(DataSource.class);
            JdbcTemplate ragJdbcTemplate = context.getBean("ragJdbcTemplate", JdbcTemplate.class);
            assertThat(ragJdbcTemplate.getDataSource()).isSameAs(primaryDataSource);

            // jdbcTemplate 仍是按类型注入时的主候选
            assertThat(context.getBean(JdbcTemplate.class))
                    .isSameAs(context.getBean("jdbcTemplate", JdbcTemplate.class));
        });
    }

    @Test
    void ragHostWithoutUserShouldFailStartupWithMissingKeyMessage() {
        baseRunner.withPropertyValues(
                        "alphafrog.datasource.rag.host=127.0.0.1",
                        "alphafrog.datasource.rag.password=alphafrog_rag")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = deepestThrowable(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class);
                    assertThat(root.getMessage()).contains("alphafrog.datasource.rag.user");
                });
    }

    @Test
    void ragHostWithoutPasswordShouldFailStartupWithMissingKeyMessage() {
        baseRunner.withPropertyValues(
                        "alphafrog.datasource.rag.host=127.0.0.1",
                        "alphafrog.datasource.rag.user=alphafrog_rag")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = deepestThrowable(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class);
                    assertThat(root.getMessage()).contains("alphafrog.datasource.rag.password");
                });
    }

    /**
     * 沿异常因果链找到最底层异常（@Bean 方法抛出的 IllegalStateException
     * 可能被 Spring 包成 BeanCreationException，也可能原样作为启动失败抛出），
     * 以此做根因断言，两种包装方式都兼容。
     */
    private static Throwable deepestThrowable(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
