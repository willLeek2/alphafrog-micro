package world.willfrog.alphafrogmicro.asset.offexchange.meili;

import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 场外资产 MeiliSearch 同步协调器单元测试：
 * 文档主键编码（fund + __DOT__）、原始 ts_code 保留、美国共同基金缺表预检不抛异常，
 * 以及 MeiliSearch 禁用时启动不做任何查询。
 *
 * 四步同步顺序由 common 模块的 MeiliSearchDataSyncService 负责并已在那里有测试，
 * 这里不重复测 common，只验证本协调器的文档转换与启动行为。
 */
public class OffExchangeMeiliSyncCoordinatorTest {

    @Test
    public void convertToMeiliDocument_encodesIdAndKeepsRawTsCode() {
        FundInfo fund = new FundInfo();
        fund.setTsCode("000001.OF");
        fund.setName("华夏成长");
        fund.setManagement("华夏基金");
        fund.setFundType("契约型开放式");
        fund.setMarket("O");
        fund.setBenchmark("沪深300");

        Map<String, Object> doc = OffExchangeMeiliSyncCoordinator.convertToMeiliDocument(fund);

        assertEquals("fund_000001__DOT__OF", doc.get("id"));
        assertEquals("000001.OF", doc.get("ts_code"));
        assertEquals("华夏成长", doc.get("name"));
        assertEquals("华夏基金", doc.get("management"));
        assertEquals("契约型开放式", doc.get("fund_type"));
        assertEquals("O", doc.get("market"));
        assertEquals("沪深300", doc.get("benchmark"));
    }

    @Test
    public void convertToMeiliDocument_handlesMultiDotAndMissingFields() {
        FundInfo fund = new FundInfo();
        fund.setTsCode("BRK-A.US");

        Map<String, Object> doc = OffExchangeMeiliSyncCoordinator.convertToMeiliDocument(fund);

        assertEquals("fund_BRK-A__DOT__US", doc.get("id"));
        assertEquals("BRK-A.US", doc.get("ts_code"));
        assertNull(doc.get("name"));
        assertNull(doc.get("management"));
    }

    @Test
    public void checkUsFundTables_missingTables_logsAndDoesNotThrow() {
        OffExchangeMeiliClientProvider provider = mock(OffExchangeMeiliClientProvider.class);
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class))).thenReturn(null);
        OffExchangeMeiliSyncCoordinator coordinator =
                new OffExchangeMeiliSyncCoordinator(provider, fundInfoDao, jdbcTemplate);

        coordinator.checkUsFundTables();

        verify(jdbcTemplate, times(2)).queryForObject(anyString(), eq(String.class));
    }

    @Test
    public void onApplicationReady_meiliDisabled_skipsTableCheckAndSync() {
        OffExchangeMeiliClientProvider provider = mock(OffExchangeMeiliClientProvider.class);
        when(provider.enabled()).thenReturn(false);
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        OffExchangeMeiliSyncCoordinator coordinator =
                new OffExchangeMeiliSyncCoordinator(provider, fundInfoDao, jdbcTemplate);

        coordinator.onApplicationReady();

        verify(jdbcTemplate, never()).queryForObject(anyString(), eq(String.class));
        verify(fundInfoDao, never()).getFundInfoCount();
    }
}
