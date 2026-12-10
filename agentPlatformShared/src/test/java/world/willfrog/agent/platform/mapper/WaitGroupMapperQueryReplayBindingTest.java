package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 需求 06 之后 executeQuery 的会话在途统计与重放续占已经从映射里删除。
 * 本测试锁住这两条 statement 不再出现，避免旧 SQL 在运行期被再次引用。
 */
class WaitGroupMapperQueryReplayBindingTest {

    private static final String NAMESPACE = WaitGroupMapper.class.getName();

    @Test
    void executeQueryReplayStatementsAreGone() throws Exception {
        Configuration configuration = parseMapper();
        assertThat(configuration.hasStatement(NAMESPACE + ".renewExecuteQueryReplayClaim")).isFalse();
        assertThat(configuration.hasStatement(NAMESPACE + ".countInFlightExecuteQueryByUser")).isFalse();
    }

    private Configuration parseMapper() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(WaitGroupMapper.class);
        String resource = "mapper/WaitGroupMapper.xml";
        try (var input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
        return configuration;
    }
}
