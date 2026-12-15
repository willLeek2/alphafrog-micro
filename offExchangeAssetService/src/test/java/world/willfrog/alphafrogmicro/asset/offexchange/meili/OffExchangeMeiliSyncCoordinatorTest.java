package world.willfrog.alphafrogmicro.asset.offexchange.meili;

import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchDataSyncService;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 场外资产 MeiliSearch 同步协调器单元测试：
 * 境内 funds 文档主键（fund + __DOT__）、美国 us_funds 文档主键（无前缀的 __DOT__）、
 * 美国共同基金缺表预检不抛异常、正在同步时跳过触发，以及 MeiliSearch 禁用时启动不做任何查询。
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
    public void convertUsFundToMeiliDocument_idIsVfiaxDotUsWithoutPrefix() {
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        fund.setTicker("VFIAX");
        fund.setName("Vanguard 500 Index Fund");
        fund.setExchangeCode("NASDAQ");
        fund.setAssetType("Mutual Fund");

        Map<String, Object> doc = OffExchangeMeiliSyncCoordinator.convertUsFundToMeiliDocument(fund);

        assertEquals("VFIAX__DOT__US", doc.get("id"));
        assertEquals("VFIAX.US", doc.get("ts_code"));
        assertEquals("VFIAX", doc.get("ticker"));
        assertEquals("Vanguard 500 Index Fund", doc.get("name"));
        assertEquals("NASDAQ", doc.get("exchange_code"));
        assertEquals("Mutual Fund", doc.get("asset_type"));
    }

    @Test
    public void checkUsFundTables_missingTables_logsAndDoesNotThrow() {
        OffExchangeMeiliSyncCoordinator coordinator = coordinatorWith(
                mock(OffExchangeMeiliClientProvider.class),
                mock(FundInfoDao.class),
                mock(UsFundInfoDao.class),
                jdbcMissingTables());

        assertFalse(coordinator.checkUsFundTables());
        verify(coordinatorJdbc, times(2)).queryForObject(anyString(), eq(String.class));
    }

    @Test
    public void onApplicationReady_meiliDisabled_skipsTableCheckAndSync() {
        OffExchangeMeiliClientProvider provider = mock(OffExchangeMeiliClientProvider.class);
        when(provider.enabled()).thenReturn(false);
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        UsFundInfoDao usFundInfoDao = mock(UsFundInfoDao.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        OffExchangeMeiliSyncCoordinator coordinator =
                coordinatorWith(provider, fundInfoDao, usFundInfoDao, jdbcTemplate);

        coordinator.onApplicationReady();

        verify(jdbcTemplate, never()).queryForObject(anyString(), eq(String.class));
        verify(fundInfoDao, never()).getFundInfoCount();
        verify(usFundInfoDao, never()).getCount();
        verify(usFundInfoDao, never()).getAll(anyInt(), anyInt());
    }

    @Test
    public void triggerUsFundsFullSync_isSyncing_skipsWithoutFetching() {
        OffExchangeMeiliClientProvider provider = mock(OffExchangeMeiliClientProvider.class);
        when(provider.enabled()).thenReturn(true);
        UsFundInfoDao usFundInfoDao = mock(UsFundInfoDao.class);
        OffExchangeMeiliSyncCoordinator coordinator = coordinatorWith(
                provider, mock(FundInfoDao.class), usFundInfoDao, mock(JdbcTemplate.class));
        MeiliSearchDataSyncService syncService = mock(MeiliSearchDataSyncService.class);
        when(syncService.isSyncing()).thenReturn(true);
        coordinator.usFundSyncService = syncService;

        OffExchangeMeiliSyncCoordinator.TriggerResult result = coordinator.triggerUsFundsFullSync();

        assertFalse(result.isAccepted());
        assertEquals("同步任务已在进行中", result.reason());
        verify(usFundInfoDao, never()).getCount();
        verify(usFundInfoDao, never()).getAll(anyInt(), anyInt());
        verify(syncService, never()).asyncFullSync(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    public void triggerUsFundsFullSync_notSyncing_startsFullSync() {
        OffExchangeMeiliClientProvider provider = mock(OffExchangeMeiliClientProvider.class);
        when(provider.enabled()).thenReturn(true);
        UsFundInfoDao usFundInfoDao = mock(UsFundInfoDao.class);
        when(usFundInfoDao.getCount()).thenReturn(1);
        OffExchangeMeiliSyncCoordinator coordinator = coordinatorWith(
                provider, mock(FundInfoDao.class), usFundInfoDao, mock(JdbcTemplate.class));
        MeiliSearchDataSyncService syncService = mock(MeiliSearchDataSyncService.class);
        when(syncService.isSyncing()).thenReturn(false);
        when(syncService.asyncFullSync(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(
                        MeiliSearchDataSyncService.SyncResult.success(1, 1)));
        coordinator.usFundSyncService = syncService;

        OffExchangeMeiliSyncCoordinator.TriggerResult result = coordinator.triggerUsFundsFullSync();

        assertTrue(result.isAccepted());
        verify(usFundInfoDao).getCount();
        verify(syncService).asyncFullSync(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), eq(1));
    }

    private JdbcTemplate coordinatorJdbc;

    private JdbcTemplate jdbcMissingTables() {
        coordinatorJdbc = mock(JdbcTemplate.class);
        when(coordinatorJdbc.queryForObject(anyString(), eq(String.class))).thenReturn(null);
        return coordinatorJdbc;
    }

    private static OffExchangeMeiliSyncCoordinator coordinatorWith(
            OffExchangeMeiliClientProvider provider,
            FundInfoDao fundInfoDao,
            UsFundInfoDao usFundInfoDao,
            JdbcTemplate jdbcTemplate) {
        return new OffExchangeMeiliSyncCoordinator(provider, fundInfoDao, usFundInfoDao, jdbcTemplate);
    }
}
