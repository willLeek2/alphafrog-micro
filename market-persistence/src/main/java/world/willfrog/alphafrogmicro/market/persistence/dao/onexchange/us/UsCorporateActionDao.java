package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsCorporateAction;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface UsCorporateActionDao {

    @Select("SELECT * FROM alphafrog_us_corporate_action " +
            "WHERE ts_code = #{tsCode} AND ex_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY ex_date")
    @Results(id = "usCorporateActionMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "action_type", property = "actionType"),
            @Result(column = "amount_or_factor", property = "amountOrFactor"),
            @Result(column = "ex_date", property = "exDate"),
            @Result(column = "declaration_date", property = "declarationDate"),
            @Result(column = "record_date", property = "recordDate"),
            @Result(column = "pay_date", property = "payDate"),
            @Result(column = "raw_payload_json", property = "rawPayloadJson")
    })
    List<UsCorporateAction> getByTsCodeAndExDateRange(@Param("tsCode") String tsCode,
                                                      @Param("startDate") LocalDate startDate,
                                                      @Param("endDate") LocalDate endDate);

    @Insert("INSERT INTO alphafrog_us_corporate_action " +
            "(ts_code, action_type, amount_or_factor, ex_date, declaration_date, record_date, " +
            " pay_date, raw_payload_json) " +
            "VALUES (#{tsCode}, #{actionType}, #{amountOrFactor}, #{exDate}, #{declarationDate}, " +
            "#{recordDate}, #{payDate}, #{rawPayloadJson}::jsonb) " +
            "ON CONFLICT (ts_code, action_type, ex_date) DO UPDATE SET " +
            "amount_or_factor = EXCLUDED.amount_or_factor, " +
            "declaration_date = EXCLUDED.declaration_date, " +
            "record_date = EXCLUDED.record_date, " +
            "pay_date = EXCLUDED.pay_date, " +
            "raw_payload_json = EXCLUDED.raw_payload_json")
    int upsert(UsCorporateAction row);
}
