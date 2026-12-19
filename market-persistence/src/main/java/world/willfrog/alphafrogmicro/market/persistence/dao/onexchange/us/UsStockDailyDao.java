package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface UsStockDailyDao {

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    @Results(id = "usStockDailyMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "volume", property = "volume"),
            @Result(column = "adj_open", property = "adjOpen"),
            @Result(column = "adj_high", property = "adjHigh"),
            @Result(column = "adj_low", property = "adjLow"),
            @Result(column = "adj_close", property = "adjClose"),
            @Result(column = "adj_volume", property = "adjVolume"),
            @Result(column = "div_cash", property = "divCash"),
            @Result(column = "split_factor", property = "splitFactor"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt"),
            @Result(column = "written_at", property = "writtenAt"),
            @Result(column = "data_revision", property = "dataRevision")
    })
    List<UsStockDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                               @Param("startDate") LocalDate startDate,
                                               @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @ResultMap("usStockDailyMap")
    UsStockDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                         @Param("tradeDate") LocalDate tradeDate);

    @Select("SELECT trade_date FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    List<LocalDate> getExistingTradeDates(@Param("tsCode") String tsCode,
                                          @Param("startDate") LocalDate startDate,
                                          @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @ResultMap("usStockDailyMap")
    List<UsStockDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                         @Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_us_stock_daily " +
            "(ts_code, trade_date, open, high, low, close, volume, " +
            " adj_open, adj_high, adj_low, adj_close, adj_volume, div_cash, split_factor, " +
            " created_at, updated_at, written_at, data_revision) " +
            "VALUES (#{tsCode}, #{tradeDate}, #{open}, #{high}, #{low}, #{close}, #{volume}, " +
            "#{adjOpen}, #{adjHigh}, #{adjLow}, #{adjClose}, #{adjVolume}, #{divCash}, #{splitFactor}, " +
            "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, timezone('Asia/Shanghai', now()), 1) " +
            "ON CONFLICT (ts_code, trade_date) DO UPDATE SET " +
            "open = EXCLUDED.open, high = EXCLUDED.high, low = EXCLUDED.low, close = EXCLUDED.close, " +
            "volume = EXCLUDED.volume, adj_open = EXCLUDED.adj_open, adj_high = EXCLUDED.adj_high, " +
            "adj_low = EXCLUDED.adj_low, adj_close = EXCLUDED.adj_close, adj_volume = EXCLUDED.adj_volume, " +
            "div_cash = EXCLUDED.div_cash, split_factor = EXCLUDED.split_factor, " +
            "updated_at = CURRENT_TIMESTAMP")
    int upsert(UsStockDaily row);
}
