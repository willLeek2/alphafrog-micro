package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditLogDao;
import world.willfrog.alphafrogmicro.common.dao.agent.WorkspaceArchiveQueryDao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 前端归档查询服务不依赖对象存储环境变量即可装配。
 */
class WorkspaceArchiveWebServiceContextTest {

    @Test
    void startsWithoutOssEnvironmentProperties() {
        new ApplicationContextRunner()
                .withBean(WorkspaceArchiveQueryDao.class, () -> mock(WorkspaceArchiveQueryDao.class))
                .withBean(AdminAuditLogDao.class, () -> mock(AdminAuditLogDao.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withUserConfiguration(WorkspaceArchiveWebService.class, HttpUrlArchiveObjectFetcher.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(WorkspaceArchiveWebService.class);
                    assertThat(ctx.getEnvironment().getProperty("AF_OSS_ENDPOINT")).isNull();
                    assertThat(ctx.getEnvironment().getProperty("AF_OSS_BUCKET")).isNull();
                    assertThat(ctx.getEnvironment().getProperty("AF_OSS_ACCESS_KEY_ID")).isNull();
                    assertThat(ctx.getEnvironment().getProperty("AF_OSS_ACCESS_KEY_SECRET")).isNull();
                });
    }
}
