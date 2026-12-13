package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.util.List;

/**
 * 美股日线行情只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface UsStockDailyDao {

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    @Results({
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
            @Result(column = "split_factor", property = "splitFactor")
    })
    List<UsStockDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                               @Param("startDate") long startDate,
                                               @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @Results({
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
            @Result(column = "split_factor", property = "splitFactor")
    })
    UsStockDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                         @Param("tradeDate") long tradeDate);

    @Select("SELECT trade_date FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    List<Long> getExistingTradeDates(@Param("tsCode") String tsCode,
                                     @Param("startDate") long startDate,
                                     @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @Results({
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
            @Result(column = "split_factor", property = "splitFactor")
    })
    List<UsStockDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                         @Param("limit") int limit);
}
