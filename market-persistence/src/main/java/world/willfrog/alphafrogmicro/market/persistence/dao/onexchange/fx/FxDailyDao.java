package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface FxDailyDao {

    @Select("SELECT * FROM alphafrog_fx_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    @Results(id = "fxDailyMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt")
    })
    List<FxDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                          @Param("startDate") LocalDate startDate,
                                          @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_fx_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @ResultMap("fxDailyMap")
    FxDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                    @Param("tradeDate") LocalDate tradeDate);

    @Select("SELECT * FROM alphafrog_fx_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @ResultMap("fxDailyMap")
    List<FxDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                    @Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_fx_daily " +
            "(ts_code, ticker, trade_date, open, high, low, close, created_at, updated_at) " +
            "VALUES (#{tsCode}, #{ticker}, #{tradeDate}, #{open}, #{high}, #{low}, #{close}, " +
            "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (ts_code, trade_date) DO UPDATE SET " +
            "ticker = EXCLUDED.ticker, open = EXCLUDED.open, high = EXCLUDED.high, " +
            "low = EXCLUDED.low, close = EXCLUDED.close, updated_at = CURRENT_TIMESTAMP")
    int upsert(FxDaily row);
}
