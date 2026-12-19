package world.willfrog.alphafrogmicro.domestic.fetch.utils;

import com.alibaba.fastjson.JSONArray;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomesticStockStoreUtilsOverwriteTest {

    private SqlSessionFactory sqlSessionFactory;
    private SqlSession sqlSession;
    private StockQuoteDao dao;
    private DomesticStockStoreUtils storeUtils;

    @BeforeEach
    void setUp() {
        sqlSessionFactory = mock(SqlSessionFactory.class);
        sqlSession = mock(SqlSession.class);
        dao = mock(StockQuoteDao.class);
        when(sqlSessionFactory.openSession()).thenReturn(sqlSession);
        when(sqlSession.getMapper(StockQuoteDao.class)).thenReturn(dao);
        storeUtils = new DomesticStockStoreUtils(sqlSessionFactory);
    }

    @Test
    void newDailyRow_updatesQuoteColumnsWithoutArchive() {
        when(dao.insertStockDaily(any(StockDaily.class))).thenReturn(1);

        int stored = storeUtils.storeStockDailyByRawTuShareOutput(dailyRows(), dailyFields());

        assertEquals(1, stored);
        verify(dao).updateStockDailyQuoteColumns(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
        verify(sqlSession).commit();
    }

    @Test
    void changedDailyRow_archivesThenBumpsRevision() {
        when(dao.insertStockDaily(any(StockDaily.class))).thenReturn(0);
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setClose(10.0);
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);

        int stored = storeUtils.storeStockDailyByRawTuShareOutput(dailyRows(), dailyFields());

        assertEquals(1, stored);
        InOrder order = inOrder(dao);
        order.verify(dao).archiveCurrent(eq("000001.SZ"), anyLong());
        order.verify(dao).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
        verify(dao, never()).updateStockDailyQuoteColumns(any(StockDaily.class));
    }

    @Test
    void unchangedDailyRow_doesNotArchive() {
        when(dao.insertStockDaily(any(StockDaily.class))).thenReturn(0);
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setClose(11.5);
        locked.setOpen(11.0);
        locked.setHigh(12.0);
        locked.setLow(10.5);
        locked.setPreClose(11.2);
        locked.setChange(0.3);
        locked.setPctChg(2.67);
        locked.setVol(1000.0);
        locked.setAmount(11000.0);
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);

        JSONArray fields = dailyFields();
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add(11.5);
        row.add(11.0);
        row.add(12.0);
        row.add(10.5);
        row.add(11.2);
        row.add(0.3);
        row.add(2.67);
        row.add(1000.0);
        row.add(11000.0);
        data.add(row);

        int stored = storeUtils.storeStockDailyByRawTuShareOutput(data, fields);

        assertEquals(1, stored);
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
    }

    @Test
    void dailyBasic_zeroDoesNotArchive_positiveArchives() {
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setValuation("{\"pe\":1}");
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);

        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        fields.add("pe");
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add("2");
        data.add(row);

        int stored = storeUtils.storeDailyBasicByRawTuShareOutput(data, fields);

        assertEquals(1, stored);
        verify(dao).archiveCurrent(eq("000001.SZ"), anyLong());
        verify(dao).updateDailyBasicAndBumpRevision(any(StockDaily.class));
        verify(dao, never()).insertDailyBasicIfAbsent(any(StockDaily.class));
    }

    @Test
    void adjFactor_missingRowInsertsWithoutArchive() {
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(null);

        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        fields.add("adj_factor");
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add("1.2");
        data.add(row);

        int stored = storeUtils.storeAdjFactorByRawTuShareOutput(data, fields);

        assertEquals(1, stored);
        verify(dao).insertAdjFactorIfAbsent(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateAdjFactorAndBumpRevision(any(StockDaily.class));
    }

    private static JSONArray dailyFields() {
        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        fields.add("close");
        fields.add("open");
        fields.add("high");
        fields.add("low");
        fields.add("pre_close");
        fields.add("change");
        fields.add("pct_chg");
        fields.add("vol");
        fields.add("amount");
        return fields;
    }

    private static JSONArray dailyRows() {
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add(11.5);
        row.add(11.0);
        row.add(12.0);
        row.add(10.5);
        row.add(11.2);
        row.add(0.3);
        row.add(2.67);
        row.add(1000.0);
        row.add(11000.0);
        data.add(row);
        return data;
    }
}
