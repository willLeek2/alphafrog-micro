package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;

import java.util.List;

/**
 * 加密货币日线行情只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface CryptoDailyDao {

    @Select("SELECT * FROM alphafrog_crypto_daily " +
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
            @Result(column = "volume", property = "volume")
    })
    List<CryptoDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                              @Param("startDate") long startDate,
                                              @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "volume", property = "volume")
    })
    CryptoDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                        @Param("tradeDate") long tradeDate);

    @Select("SELECT trade_date FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    List<Long> getExistingTradeDates(@Param("tsCode") String tsCode,
                                     @Param("startDate") long startDate,
                                     @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "volume", property = "volume")
    })
    List<CryptoDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                        @Param("limit") int limit);
}
