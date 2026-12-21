package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock;

import org.apache.ibatis.annotations.*;
import org.springframework.cache.annotation.Cacheable;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;

import java.util.List;

@Mapper
public interface StockQuoteDao {

    @Insert({
            "INSERT INTO alphafrog_stock_daily (ts_code, trade_date, close, open, high, low, pre_close, change, pct_chg, vol, amount, written_at, data_revision) " +
                    "VALUES (#{tsCode}, #{tradeDate}, #{close}, #{open}, #{high}, #{low}, #{preClose}, #{change}," +
                    " #{pctChg}, #{vol}, #{amount}, timezone('Asia/Shanghai', now()), 1)" +
                    "ON CONFLICT(ts_code, trade_date) DO NOTHING"
    })
    int insertStockDaily(StockDaily stockDaily);

    // 日线任务补齐骨架行行情列：新插入同一事务内调用，不归档、不递增修订号
    @Update({
            "UPDATE alphafrog_stock_daily SET close = #{close}, open = #{open}, high = #{high}, low = #{low}," +
                    " pre_close = #{preClose}, change = #{change}, pct_chg = #{pctChg}, vol = #{vol}, amount = #{amount}" +
                    " WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    int updateStockDailyQuoteColumns(StockDaily stockDaily);

    @Select("SELECT * FROM alphafrog_stock_daily WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate} FOR UPDATE")
    @Results(id = "stockDailyLockMap", value = {
            @Result(property = "stockDailyId", column = "id", id = true),
            @Result(property = "tsCode", column = "ts_code"),
            @Result(property = "tradeDate", column = "trade_date"),
            @Result(property = "close", column = "close"),
            @Result(property = "open", column = "open"),
            @Result(property = "high", column = "high"),
            @Result(property = "low", column = "low"),
            @Result(property = "preClose", column = "pre_close"),
            @Result(property = "change", column = "change"),
            @Result(property = "pctChg", column = "pct_chg"),
            @Result(property = "vol", column = "vol"),
            @Result(property = "amount", column = "amount"),
            @Result(property = "adjFactor", column = "adj_factor"),
            @Result(property = "valuation", column = "valuation"),
            @Result(property = "shareTurnover", column = "share_turnover"),
            @Result(property = "writtenAt", column = "written_at"),
            @Result(property = "dataRevision", column = "data_revision")
    })
    StockDaily lockByTsCodeAndTradeDate(@Param("tsCode") String tsCode, @Param("tradeDate") long tradeDate);

    @Insert({
            "INSERT INTO alphafrog_stock_daily_history ",
            "(ts_code, trade_date, close, open, high, low, pre_close, change, pct_chg, vol, amount, ",
            " adj_factor, valuation, share_turnover, written_at, data_revision, archived_at) ",
            "SELECT ts_code, trade_date, close, open, high, low, pre_close, change, pct_chg, vol, amount, ",
            " adj_factor, valuation, share_turnover, written_at, COALESCE(data_revision, 0), ",
            " timezone('Asia/Shanghai', now()) ",
            "FROM alphafrog_stock_daily WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    int archiveCurrent(@Param("tsCode") String tsCode, @Param("tradeDate") long tradeDate);

    @Update({
            "UPDATE alphafrog_stock_daily SET close = #{close}, open = #{open}, high = #{high}, low = #{low},",
            " pre_close = #{preClose}, change = #{change}, pct_chg = #{pctChg}, vol = #{vol}, amount = #{amount},",
            " written_at = timezone('Asia/Shanghai', now()), data_revision = COALESCE(data_revision, 0) + 1",
            " WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    int updateQuoteColumnsAndBumpRevision(StockDaily stockDaily);

    @Insert({
            "INSERT INTO alphafrog_stock_daily (ts_code, trade_date, valuation, share_turnover, written_at, data_revision) ",
            "VALUES (#{tsCode}, #{tradeDate}, #{valuation}::jsonb, #{shareTurnover}::jsonb, timezone('Asia/Shanghai', now()), 1) ",
            "ON CONFLICT(ts_code, trade_date) DO NOTHING"
    })
    int insertDailyBasicIfAbsent(StockDaily stockDaily);

    @Update({
            "UPDATE alphafrog_stock_daily SET valuation = #{valuation}::jsonb, share_turnover = #{shareTurnover}::jsonb,",
            " written_at = timezone('Asia/Shanghai', now()), data_revision = COALESCE(data_revision, 0) + 1",
            " WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    int updateDailyBasicAndBumpRevision(StockDaily stockDaily);

    @Select({
            "SELECT (valuation IS DISTINCT FROM #{valuation}::jsonb",
            "    OR share_turnover IS DISTINCT FROM #{shareTurnover}::jsonb)",
            "FROM alphafrog_stock_daily",
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    Boolean dailyBasicChanged(StockDaily pojo);

    @Insert({
            "INSERT INTO alphafrog_stock_daily (ts_code, trade_date, adj_factor, written_at, data_revision) ",
            "VALUES (#{tsCode}, #{tradeDate}, #{adjFactor}, timezone('Asia/Shanghai', now()), 1) ",
            "ON CONFLICT(ts_code, trade_date) DO NOTHING"
    })
    int insertAdjFactorIfAbsent(StockDaily stockDaily);

    @Update({
            "UPDATE alphafrog_stock_daily SET adj_factor = #{adjFactor},",
            " written_at = timezone('Asia/Shanghai', now()), data_revision = COALESCE(data_revision, 0) + 1",
            " WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}"
    })
    int updateAdjFactorAndBumpRevision(StockDaily stockDaily);

    @Select("SELECT * FROM alphafrog_stock_daily WHERE ts_code = #{tsCode} AND trade_date between #{startDate} and #{endDate}")
    @Results({
            @Result(property = "stockDailyId", column = "id", id = true),
            @Result(property = "tsCode", column = "ts_code"),
            @Result(property = "tradeDate", column = "trade_date"),
            @Result(property = "close", column = "close"),
            @Result(property = "open", column = "open"),
            @Result(property = "high", column = "high"),
            @Result(property = "low", column = "low"),
            @Result(property = "preClose", column = "pre_close"),
            @Result(property = "change", column = "change"),
            @Result(property = "pctChg", column = "pct_chg"),
            @Result(property = "vol", column = "vol"),
            @Result(property = "amount", column = "amount"),
            @Result(property = "writtenAt", column = "written_at"),
            @Result(property = "dataRevision", column = "data_revision")
    })
    @Cacheable(value = "stockDailyCacheV2", key = "'domestic:stock_daily:' + #tsCode + ':' + #startDate + ':' + #endDate", cacheManager = "stockDailyCacheManager")
    List<StockDaily> getStockDailyByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                                       @Param("startDate") long startDate, @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_stock_daily WHERE trade_date = #{tradeDateTimestamp}")
    List<StockDaily> getStockDailyByTradeDate(@Param("tradeDateTimestamp") long tradeDateTimestamp);
}
