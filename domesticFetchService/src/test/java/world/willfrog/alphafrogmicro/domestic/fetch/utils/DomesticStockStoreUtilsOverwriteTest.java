package world.willfrog.alphafrogmicro.domestic.fetch.utils;

import com.alibaba.fastjson.JSONArray;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;

import javax.sql.DataSource;
import java.sql.Connection;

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

    private StockQuoteDao dao;
    private DomesticStockStoreUtils storeUtils;

    @BeforeEach
    void setUp() {
        dao = mock(StockQuoteDao.class);
        storeUtils = new DomesticStockStoreUtils(
                mock(SqlSessionFactory.class), dao, passthroughTransactionManager());
    }

    @Test
    void newDailyRow_updatesQuoteColumnsWithoutArchive() {
        when(dao.insertStockDaily(any(StockDaily.class))).thenReturn(1);

        int stored = storeUtils.storeStockDailyByRawTuShareOutput(dailyRows(), dailyFields());

        assertEquals(1, stored);
        verify(dao).updateStockDailyQuoteColumns(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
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

        int stored = storeUtils.storeStockDailyByRawTuShareOutput(dailyRows(), dailyFields());

        assertEquals(1, stored);
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
    }

    @Test
    void dailyBasic_changedArchives() {
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setValuation("{\"pe\": 1}");
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);
        when(dao.dailyBasicChanged(any(StockDaily.class))).thenReturn(true);

        int stored = storeUtils.storeDailyBasicByRawTuShareOutput(dailyBasicRows("2"), dailyBasicFields());

        assertEquals(1, stored);
        verify(dao).archiveCurrent(eq("000001.SZ"), anyLong());
        verify(dao).updateDailyBasicAndBumpRevision(any(StockDaily.class));
        verify(dao, never()).insertDailyBasicIfAbsent(any(StockDaily.class));
    }

    @Test
    void dailyBasic_sameContentDifferentJsonText_doesNotArchive() {
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setValuation("{\"pe\": 1}");
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);
        when(dao.dailyBasicChanged(any(StockDaily.class))).thenReturn(false);

        int stored = storeUtils.storeDailyBasicByRawTuShareOutput(dailyBasicRows("1"), dailyBasicFields());

        assertEquals(1, stored);
        verify(dao).dailyBasicChanged(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateDailyBasicAndBumpRevision(any(StockDaily.class));
    }

    @Test
    void dailyBasic_missingRowInsertsWithoutArchive() {
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(null);

        int stored = storeUtils.storeDailyBasicByRawTuShareOutput(dailyBasicRows("1"), dailyBasicFields());

        assertEquals(1, stored);
        verify(dao).insertDailyBasicIfAbsent(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
    }

    @Test
    void adjFactor_missingRowInsertsWithoutArchive() {
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(null);

        int stored = storeUtils.storeAdjFactorByRawTuShareOutput(adjFactorRows("1.2"), adjFactorFields());

        assertEquals(1, stored);
        verify(dao).insertAdjFactorIfAbsent(any(StockDaily.class));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());
        verify(dao, never()).updateAdjFactorAndBumpRevision(any(StockDaily.class));
    }

    @Test
    void adjFactor_changedArchives_unchangedDoesNot() {
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setAdjFactor(1.2);
        when(dao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);

        assertEquals(1, storeUtils.storeAdjFactorByRawTuShareOutput(adjFactorRows("1.2"), adjFactorFields()));
        verify(dao, never()).archiveCurrent(anyString(), anyLong());

        locked.setAdjFactor(1.1);
        assertEquals(1, storeUtils.storeAdjFactorByRawTuShareOutput(adjFactorRows("1.2"), adjFactorFields()));
        verify(dao).archiveCurrent(eq("000001.SZ"), anyLong());
        verify(dao).updateAdjFactorAndBumpRevision(any(StockDaily.class));
    }

    @Test
    void bumpFailure_rollsBackSpringManagedConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);

        StockQuoteDao txDao = mock(StockQuoteDao.class);
        when(txDao.insertStockDaily(any(StockDaily.class))).thenReturn(0);
        StockDaily locked = new StockDaily();
        locked.setTsCode("000001.SZ");
        locked.setClose(10.0);
        when(txDao.lockByTsCodeAndTradeDate(eq("000001.SZ"), anyLong())).thenReturn(locked);
        when(txDao.updateQuoteColumnsAndBumpRevision(any(StockDaily.class)))
                .thenThrow(new RuntimeException("bump failed"));

        DomesticStockStoreUtils txStore = new DomesticStockStoreUtils(
                mock(SqlSessionFactory.class), txDao, transactionManager);

        int stored = txStore.storeStockDailyByRawTuShareOutput(dailyRows(), dailyFields());

        assertEquals(-2, stored);
        verify(txDao).archiveCurrent(eq("000001.SZ"), anyLong());
        InOrder order = inOrder(connection, txDao);
        order.verify(connection).setAutoCommit(false);
        order.verify(txDao).archiveCurrent(eq("000001.SZ"), anyLong());
        order.verify(txDao).updateQuoteColumnsAndBumpRevision(any(StockDaily.class));
        order.verify(connection).rollback();
        verify(connection, never()).commit();
    }

    private static PlatformTransactionManager passthroughTransactionManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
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

    private static JSONArray dailyBasicFields() {
        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        fields.add("pe");
        return fields;
    }

    private static JSONArray dailyBasicRows(String pe) {
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add(pe);
        data.add(row);
        return data;
    }

    private static JSONArray adjFactorFields() {
        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        fields.add("adj_factor");
        return fields;
    }

    private static JSONArray adjFactorRows(String adjFactor) {
        JSONArray data = new JSONArray();
        JSONArray row = new JSONArray();
        row.add("000001.SZ");
        row.add("20240102");
        row.add(adjFactor);
        data.add(row);
        return data;
    }
}
