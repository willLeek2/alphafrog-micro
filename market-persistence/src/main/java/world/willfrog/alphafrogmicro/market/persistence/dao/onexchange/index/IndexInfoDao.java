package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;

import java.util.List;

@Mapper
public interface IndexInfoDao {

    @Insert("INSERT INTO alphafrog_index_info (ts_code, name, fullname, market, publisher, index_type, category, base_date, base_point, list_date, weight_rule,\"desc\", exp_date) " +
            "VALUES (#{tsCode}, #{name}, #{fullName}, #{market}, #{publisher}, #{indexType}, #{category}, #{baseDate}, #{basePoint}, #{listDate}, #{weightRule}, #{desc}, #{expDate})" +
            "ON CONFLICT (ts_code) DO NOTHING")
    int insertIndexInfo(IndexInfo indexInfo);

    @Select("SELECT * FROM alphafrog_index_info WHERE UPPER(ts_code) = UPPER(#{tsCode}) LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> getIndexInfoByTsCode(@Param("tsCode") String tsCode, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_index_info WHERE fullname like CONCAT('%', #{fullName}, '%') LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> getIndexInfoByFullName(@Param("fullName") String fullName, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_index_info WHERE name like CONCAT('%', #{name}, '%') LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> getIndexInfoByName(@Param("name") String name, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_index_info " +
            "WHERE ts_code like CONCAT('%', #{query}, '%') " +
            "   OR fullname like CONCAT('%', #{query}, '%') " +
            "   OR name like CONCAT('%', #{query}, '%') " +
            "ORDER BY " +
            "   CASE " +
            "     WHEN ts_code = #{query} THEN 0 " +
            "     WHEN name = #{query} THEN 1 " +
            "     WHEN fullname = #{query} THEN 2 " +
            "     WHEN ts_code like CONCAT(#{query}, '%') THEN 3 " +
            "     WHEN name like CONCAT(#{query}, '%') THEN 4 " +
            "     WHEN fullname like CONCAT(#{query}, '%') THEN 5 " +
            "     ELSE 10 " +
            "   END, " +
            "   length(name) ASC, " +
            "   ts_code ASC " +
            "LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> searchIndexInfo(@Param("query") String query, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT i.*, CASE WHEN EXISTS (" +
            "       SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1" +
            "     ) THEN 1 ELSE 0 END AS has_daily " +
            "FROM alphafrog_index_info i " +
            "WHERE i.ts_code like CONCAT('%', #{query}, '%') " +
            "   OR i.fullname like CONCAT('%', #{query}, '%') " +
            "   OR i.name like CONCAT('%', #{query}, '%') " +
            "ORDER BY " +
            "   CASE WHEN EXISTS (" +
            "       SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1" +
            "     ) THEN 1 ELSE 0 END DESC, " +
            "   CASE " +
            "     WHEN i.ts_code = #{query} THEN 0 " +
            "     WHEN i.name = #{query} THEN 1 " +
            "     WHEN i.fullname = #{query} THEN 2 " +
            "     WHEN i.ts_code like CONCAT(#{query}, '%') THEN 3 " +
            "     WHEN i.name like CONCAT(#{query}, '%') THEN 4 " +
            "     WHEN i.fullname like CONCAT(#{query}, '%') THEN 5 " +
            "     ELSE 10 " +
            "   END, " +
            "   length(i.name) ASC, " +
            "   i.ts_code ASC " +
            "LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> searchIndexInfoWithDaily(@Param("query") String query, @Param("limit") int limit, @Param("offset") int offset);

    @Select({"<script>",
            "SELECT i.*, CASE WHEN EXISTS (",
            "       SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1",
            "     ) THEN 1 ELSE 0 END AS has_daily ",
            "FROM alphafrog_index_info i ",
            "WHERE (i.ts_code like CONCAT('%', #{query}, '%') ",
            "   OR i.fullname like CONCAT('%', #{query}, '%') ",
            "   OR i.name like CONCAT('%', #{query}, '%')) ",
            "<if test='!includeNoQuoteIndices'>",
            "AND EXISTS (SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1) ",
            "</if>",
            "ORDER BY ",
            "   CASE WHEN EXISTS (",
            "       SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1",
            "     ) THEN 1 ELSE 0 END DESC, ",
            "   CASE ",
            "     WHEN i.ts_code = #{query} THEN 0 ",
            "     WHEN i.name = #{query} THEN 1 ",
            "     WHEN i.fullname = #{query} THEN 2 ",
            "     WHEN i.ts_code like CONCAT(#{query}, '%') THEN 3 ",
            "     WHEN i.name like CONCAT(#{query}, '%') THEN 4 ",
            "     WHEN i.fullname like CONCAT(#{query}, '%') THEN 5 ",
            "     ELSE 10 ",
            "   END, ",
            "   length(i.name) ASC, ",
            "   i.ts_code ASC ",
            "LIMIT #{limit} OFFSET #{offset}",
            "</script>"})
    List<IndexInfo> searchIndexInfoWithDailyFilter(@Param("query") String query,
                                                   @Param("limit") int limit,
                                                   @Param("offset") int offset,
                                                   @Param("includeNoQuoteIndices") boolean includeNoQuoteIndices);

    @Select("SELECT count(*) FROM alphafrog_index_info")
    int getIndexInfoCount();

    @Select("SELECT ts_code FROM alphafrog_index_info ORDER BY ts_code ASC LIMIT #{limit} OFFSET #{offset}")
    List<String> getAllIndexInfoTsCodes(@Param("offset") int offset,@Param("limit") int limit);

    @Select("SELECT i.ts_code FROM alphafrog_index_info i " +
            "WHERE EXISTS (" +
            "  SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1" +
            ") " +
            "ORDER BY i.ts_code ASC LIMIT #{limit} OFFSET #{offset}")
    List<String> getAllIndexInfoTsCodesWithDaily(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT * FROM alphafrog_index_info ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> getAllIndexInfo(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT i.*, CASE WHEN EXISTS (" +
            "       SELECT 1 FROM alphafrog_index_daily d WHERE d.ts_code = i.ts_code LIMIT 1" +
            "     ) THEN 1 ELSE 0 END AS has_daily " +
            "FROM alphafrog_index_info i " +
            "ORDER BY i.ts_code LIMIT #{limit} OFFSET #{offset}")
    List<IndexInfo> getAllIndexInfoWithDaily(@Param("offset") int offset, @Param("limit") int limit);

}
