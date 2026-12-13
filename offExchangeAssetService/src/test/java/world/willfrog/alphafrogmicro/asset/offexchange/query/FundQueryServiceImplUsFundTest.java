package world.willfrog.alphafrogmicro.asset.offexchange.query;

import org.junit.Test;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundPortfolioDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;

import java.sql.SQLException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 美国共同基金查询的缺表保护：Tiingo 两张表本轮可能尚未建表，
 * PostgreSQL SQLState 42P01 或异常链消息包含 does not exist 时返回空列表并记 warn；
 * 其它数据库异常仍向上抛，由 RPC 实现统一记 error 日志并返回空响应。
 */
public class FundQueryServiceImplUsFundTest {

    private UsFundInfoDao usFundInfoDao;
    private UsFundNavDao usFundNavDao;

    private FundQueryServiceImpl newService() {
        usFundInfoDao = mock(UsFundInfoDao.class);
        usFundNavDao = mock(UsFundNavDao.class);
        Environment environment = mock(Environment.class);
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));
        return new FundQueryServiceImpl(
                mock(FundInfoDao.class),
                mock(FundNavDao.class),
                mock(FundPortfolioDao.class),
                mock(EtfShareSizeDao.class),
                usFundInfoDao,
                usFundNavDao,
                mock(OffExchangeMeiliClientProvider.class),
                environment);
    }

    private DataAccessException missingTableException() {
        SQLException sqlException = new SQLException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist", "42P01");
        return new DataAccessResourceFailureException("bad SQL grammar", sqlException);
    }

    private DataAccessException otherDatabaseException() {
        return new DataAccessResourceFailureException(
                "connection refused", new SQLException("connection refused", "08006"));
    }

    @Test
    public void findUsFundInfoByTsCode_returnsRow() {
        FundQueryServiceImpl service = newService();
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        fund.setName("Vanguard 500 Index Fund");
        fund.setCurrency("USD");
        when(usFundInfoDao.getByTsCode("VFIAX.US")).thenReturn(fund);

        List<UsFundInfo> result = service.findUsFundInfoByTsCode("VFIAX.US");

        assertEquals(1, result.size());
        assertEquals("VFIAX.US", result.get(0).getTsCode());
    }

    @Test
    public void findUsFundInfoByTsCode_missingTableReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        when(usFundInfoDao.getByTsCode(anyString())).thenThrow(missingTableException());

        List<UsFundInfo> result = service.findUsFundInfoByTsCode("VFIAX.US");

        assertEquals(0, result.size());
    }

    @Test
    public void searchUsFunds_messageWithDoesNotExistReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        DataAccessException exception = new DataAccessResourceFailureException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist");
        when(usFundInfoDao.searchByKeyword(anyString(), anyInt(), anyInt())).thenThrow(exception);

        List<UsFundInfo> result = service.searchUsFunds("Vanguard", 100);

        assertEquals(0, result.size());
    }

    @Test
    public void getUsFundNavs_missingTableReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        when(usFundNavDao.getByTsCodeAndDateRange(anyString(), anyLong(), anyLong()))
                .thenThrow(missingTableException());

        assertEquals(0, service.getUsFundNavs("VFIAX.US", 20240101L, 20240131L).size());
    }

    @Test
    public void getUsFundNavs_otherDatabaseExceptionRethrows() {
        FundQueryServiceImpl service = newService();
        when(usFundNavDao.getByTsCodeAndDateRange(anyString(), anyLong(), anyLong()))
                .thenThrow(otherDatabaseException());

        assertThrows(DataAccessException.class,
                () -> service.getUsFundNavs("VFIAX.US", 20240101L, 20240131L));
    }

    @Test
    public void isMissingTable_columnDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(FundQueryServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: column \"adj_nav\" of relation \"alphafrog_us_fund_nav\" does not exist")));
    }

    @Test
    public void isMissingTable_operatorDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(FundQueryServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: operator does not exist: text = integer")));
    }
}
