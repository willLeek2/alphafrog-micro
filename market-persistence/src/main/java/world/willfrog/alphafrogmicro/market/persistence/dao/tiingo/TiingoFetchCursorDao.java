package world.willfrog.alphafrogmicro.market.persistence.dao.tiingo;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.tiingo.TiingoFetchCursor;

@Mapper
public interface TiingoFetchCursorDao {

    @Select("SELECT cursor_key, cursor_value, updated_at FROM alphafrog_tiingo_fetch_cursor " +
            "WHERE cursor_key = #{cursorKey}")
    TiingoFetchCursor getByKey(@Param("cursorKey") String cursorKey);

    @Insert("INSERT INTO alphafrog_tiingo_fetch_cursor (cursor_key, cursor_value, updated_at) " +
            "VALUES (#{cursorKey}, #{cursorValue}, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (cursor_key) DO UPDATE SET " +
            "cursor_value = EXCLUDED.cursor_value, updated_at = CURRENT_TIMESTAMP")
    int upsert(@Param("cursorKey") String cursorKey, @Param("cursorValue") String cursorValue);
}
